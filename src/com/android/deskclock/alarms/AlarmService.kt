/*
 * Copyright (C) 2020 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.deskclock.alarms

import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Binder
import android.os.IBinder
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager

import com.android.deskclock.AlarmAlertWakeLock
import com.android.deskclock.LogUtils
import com.android.deskclock.R
import com.android.deskclock.data.DataModel
import com.android.deskclock.events.Events
import com.android.deskclock.provider.AlarmInstance
import com.android.deskclock.provider.ClockContract.InstancesColumns

/**
 * This service is in charge of starting/stopping the alarm. It will bring up and manage the
 * [AlarmActivity] as well as [AlarmKlaxon].
 *
 * Registers a broadcast receiver to listen for snooze/dismiss intents. The broadcast receiver
 * exits early if AlarmActivity is bound to prevent double-processing of the snooze/dismiss intents.
 */
class AlarmService : Service() {
    /** Binder given to AlarmActivity.  */
    private val mBinder: IBinder = Binder()

    /** Whether the service is currently bound to AlarmActivity  */
    private var mIsBound = false

    /** Listener for changes in phone state.  */
    private val mPhoneStateListener = PhoneStateChangeListener()

    /** Whether the receiver is currently registered  */
    private var mIsRegistered = false

    override fun onBind(intent: Intent?): IBinder {
        mIsBound = true
        return mBinder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        mIsBound = false
        return super.onUnbind(intent)
    }

    private lateinit var mTelephonyManager: TelephonyManager
    private var mCurrentAlarm: AlarmInstance? = null
    private lateinit var mSensorManager: SensorManager
    private var mFlipAction = ALARM_NO_ACTION
    private var mShakeAction = ALARM_NO_ACTION

    private val mFlipListener = object : SensorEventListener {
        private val samples = BooleanArray(3)
        private var sampleIndex = 0
        private var wasFaceUp = false
        private var stopped = false

        fun reset() {
            samples.fill(false)
            sampleIndex = 0
            wasFaceUp = false
            stopped = false
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

        override fun onSensorChanged(event: SensorEvent) {
            if (stopped) return
            val z = event.values[2]
            // Accelerometers are not quite accurate.
            val lower = 0.7f * SensorManager.STANDARD_GRAVITY
            val upper = 1.3f * SensorManager.STANDARD_GRAVITY
            // Add a sample overwriting the oldest one. Several samples
            // are used to avoid the erroneous values the sensor sometimes
            // returns.
            if (!wasFaceUp) {
                // Check if its face up enough.
                samples[sampleIndex] = z > lower && z < upper
                if (samples.all { it }) {
                    // face up
                    wasFaceUp = true
                    samples.fill(false)
                }
            } else {
                // Check if its face down enough.
                samples[sampleIndex] = z < -lower && z > -upper
                if (samples.all { it }) {
                    // face down
                    stopped = true
                    handleAction(mFlipAction)
                }
            }
            sampleIndex = (sampleIndex + 1) % samples.size
        }
    }

    private val mShakeListener = object : SensorEventListener {
        private val gravity = FloatArray(3)
        private var average = 0f
        private var fill = 0

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

        override fun onSensorChanged(event: SensorEvent) {
            val alpha = 0.8f
            var magnitude = 0f
            for (i in 0..2) {
                gravity[i] = alpha * gravity[i] + (1 - alpha) * event.values[i]
                magnitude += kotlin.math.abs(event.values[i] - gravity[i])
            }
            if (fill <= SHAKE_BUFFER) {
                average += magnitude
                fill++
            } else {
                if (average / SHAKE_BUFFER >= SHAKE_SENSITIVITY) handleAction(mShakeAction)
                average = 0f
                fill = 0
            }
        }
    }

    private fun startAlarm(instance: AlarmInstance) {
        LogUtils.v("AlarmService.start with instance: " + instance.mId)
        if (mCurrentAlarm != null) {
            AlarmStateManager.setMissedState(this, mCurrentAlarm!!)
            stopCurrentAlarm()
        }

        AlarmAlertWakeLock.acquireCpuWakeLock(this)

        mCurrentAlarm = instance
        AlarmNotifications.showAlarmNotification(this, mCurrentAlarm!!)
        mTelephonyManager.listen(mPhoneStateListener.init(), PhoneStateListener.LISTEN_CALL_STATE)
        AlarmKlaxon.start(this, mCurrentAlarm!!)
        sendBroadcast(Intent(ALARM_ALERT_ACTION))
        attachListeners()
    }

    private fun stopCurrentAlarm() {
        if (mCurrentAlarm == null) {
            LogUtils.v("There is no current alarm to stop")
            return
        }

        val instanceId = mCurrentAlarm!!.mId
        LogUtils.v("AlarmService.stop with instance: %s", instanceId)

        AlarmKlaxon.stop(this)
        mTelephonyManager.listen(mPhoneStateListener, PhoneStateListener.LISTEN_NONE)
        sendBroadcast(Intent(ALARM_DONE_ACTION))

        stopForeground(true /* removeNotification */)

        mCurrentAlarm = null
        detachListeners()
        AlarmAlertWakeLock.releaseCpuLock()
    }

    private val mActionsReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action: String? = intent.getAction()
            LogUtils.i("AlarmService received intent %s", action)
            if (mCurrentAlarm == null ||
                    mCurrentAlarm!!.mAlarmState != InstancesColumns.FIRED_STATE) {
                LogUtils.i("No valid firing alarm")
                return
            }

            if (mIsBound) {
                LogUtils.i("AlarmActivity bound; AlarmService no-op")
                return
            }

            when (action) {
                ALARM_SNOOZE_ACTION -> {
                    // Set the alarm state to snoozed.
                    // If this broadcast receiver is handling the snooze intent then AlarmActivity
                    // must not be showing, so always show snooze toast.
                    AlarmStateManager.setSnoozeState(context, mCurrentAlarm!!, true /* showToast */)
                    Events.sendAlarmEvent(R.string.action_snooze, R.string.label_intent)
                }
                ALARM_DISMISS_ACTION -> {
                    // Set the alarm state to dismissed.
                    AlarmStateManager.deleteInstanceAndUpdateParent(context, mCurrentAlarm!!)
                    Events.sendAlarmEvent(R.string.action_dismiss, R.string.label_intent)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        mTelephonyManager = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        // set up for flip and shake actions
        mSensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        mFlipAction = DataModel.dataModel.flipAction
        mShakeAction = DataModel.dataModel.shakeAction

        // Register the broadcast receiver
        val filter = IntentFilter(ALARM_SNOOZE_ACTION)
        filter.addAction(ALARM_DISMISS_ACTION)
        registerReceiver(mActionsReceiver, filter, Context.RECEIVER_EXPORTED)
        mIsRegistered = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        LogUtils.v("AlarmService.onStartCommand() with %s", intent)
        if (intent == null) {
            return Service.START_NOT_STICKY
        }

        val instanceId = AlarmInstance.getId(intent.getData()!!)
        when (intent.getAction()) {
            AlarmStateManager.CHANGE_STATE_ACTION -> {
                AlarmStateManager.handleIntent(this, intent)

                // If state is changed to firing, actually fire the alarm!
                val alarmState: Int = intent.getIntExtra(AlarmStateManager.ALARM_STATE_EXTRA, -1)
                if (alarmState == InstancesColumns.FIRED_STATE) {
                    val cr: ContentResolver = this.getContentResolver()
                    val instance: AlarmInstance? = AlarmInstance.getInstance(cr, instanceId)
                    if (instance == null) {
                        LogUtils.e("No instance found to start alarm: %d", instanceId)
                        if (mCurrentAlarm != null) {
                            // Only release lock if we are not firing alarm
                            AlarmAlertWakeLock.releaseCpuLock()
                        }
                    } else if (mCurrentAlarm != null && mCurrentAlarm!!.mId == instanceId) {
                        LogUtils.e("Alarm already started for instance: %d", instanceId)
                    } else {
                        startAlarm(instance)
                    }
                }
            }
            STOP_ALARM_ACTION -> {
                if (mCurrentAlarm != null && mCurrentAlarm!!.mId != instanceId) {
                    LogUtils.e("Can't stop alarm for instance: %d because current alarm is: %d",
                            instanceId, mCurrentAlarm!!.mId)
                } else {
                    stopCurrentAlarm()
                    stopSelf()
                }
            }
        }

        return Service.START_NOT_STICKY
    }

    override fun onDestroy() {
        LogUtils.v("AlarmService.onDestroy() called")
        super.onDestroy()
        if (mCurrentAlarm != null) {
            stopCurrentAlarm()
        }

        if (mIsRegistered) {
            unregisterReceiver(mActionsReceiver)
            mIsRegistered = false
        }
    }

    private inner class PhoneStateChangeListener : PhoneStateListener() {
        private var mPhoneCallState = 0

        fun init(): PhoneStateChangeListener {
            mPhoneCallState = -1
            return this
        }

        override fun onCallStateChanged(state: Int, ignored: String?) {
            if (mPhoneCallState == -1) {
                mPhoneCallState = state
            }

            if (state != TelephonyManager.CALL_STATE_IDLE && state != mPhoneCallState) {
                startService(AlarmStateManager.createStateChangeIntent(this@AlarmService,
                        "AlarmService", mCurrentAlarm!!, InstancesColumns.MISSED_STATE))
            }
        }
    }

    private fun attachListeners() {
        val accelerometer = mSensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        if (mFlipAction != ALARM_NO_ACTION) {
            mFlipListener.reset()
            mSensorManager.registerListener(mFlipListener, accelerometer,
                    SensorManager.SENSOR_DELAY_NORMAL, 300_000)
        }
        if (mShakeAction != ALARM_NO_ACTION) {
            mSensorManager.registerListener(mShakeListener, accelerometer,
                    SensorManager.SENSOR_DELAY_GAME, 50_000)
        }
    }

    private fun detachListeners() {
        mSensorManager.unregisterListener(mFlipListener)
        mSensorManager.unregisterListener(mShakeListener)
    }

    private fun handleAction(action: Int) {
        val alarm = mCurrentAlarm ?: return
        when (action) {
            ALARM_SNOOZE -> {
                // Setup Snooze Action
                AlarmStateManager.setSnoozeState(this, alarm, true)
            }
            ALARM_DISMISS -> {
                // Setup Dismiss Action
                AlarmStateManager.deleteInstanceAndUpdateParent(this, alarm)
            }
        }
    }

    companion object {
        // constants for no action/snooze/dismiss
        private const val ALARM_NO_ACTION = 0
        private const val ALARM_SNOOZE = 1
        private const val ALARM_DISMISS = 2

        // default action for flip and shake
        private const val DEFAULT_ACTION = "0"
        private const val SHAKE_SENSITIVITY = 16f
        private const val SHAKE_BUFFER = 5

        /**
         * AlarmActivity and AlarmService (when unbound) listen for this broadcast intent
         * so that other applications can snooze the alarm (after ALARM_ALERT_ACTION and before
         * ALARM_DONE_ACTION).
         */
        const val ALARM_SNOOZE_ACTION = "com.android.deskclock.ALARM_SNOOZE"

        /**
         * AlarmActivity and AlarmService listen for this broadcast intent so that other
         * applications can dismiss the alarm (after ALARM_ALERT_ACTION and before ALARM_DONE_ACTION).
         */
        const val ALARM_DISMISS_ACTION = "com.android.deskclock.ALARM_DISMISS"

        /** A public action sent by AlarmService when the alarm has started.  */
        const val ALARM_ALERT_ACTION = "com.android.deskclock.ALARM_ALERT"

        /** A public action sent by AlarmService when the alarm has stopped for any reason.  */
        const val ALARM_DONE_ACTION = "com.android.deskclock.ALARM_DONE"

        /** Private action used to stop an alarm with this service.  */
        const val STOP_ALARM_ACTION = "STOP_ALARM"

        /**
         * Utility method to help stop an alarm properly. Nothing will happen, if alarm is not firing
         * or using a different instance.
         *
         * @param context application context
         * @param instance you are trying to stop
         */
        @JvmStatic
        fun stopAlarm(context: Context, instance: AlarmInstance) {
            val intent: Intent =
                    AlarmInstance.createIntent(context, AlarmService::class.java, instance.mId)
                            .setAction(STOP_ALARM_ACTION)

            // We don't need a wake lock here, since we are trying to kill an alarm
            context.startService(intent)
        }
    }
}
