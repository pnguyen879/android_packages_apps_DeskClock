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

package com.android.deskclock

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.format.DateUtils
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.appcompat.app.ActionBar
import androidx.appcompat.widget.Toolbar
import androidx.fragment.app.Fragment

import com.android.deskclock.FabContainer.UpdateFabFlag
import com.android.deskclock.LabelDialogFragment.AlarmLabelDialogHandler
import com.android.deskclock.actionbarmenu.MenuItemControllerFactory
import com.android.deskclock.actionbarmenu.NightModeMenuItemController
import com.android.deskclock.actionbarmenu.OptionsMenuManager
import com.android.deskclock.actionbarmenu.SettingsMenuItemController
import com.android.deskclock.data.DataModel
import com.android.deskclock.data.OnSilentSettingsListener
import com.android.deskclock.events.Events
import com.android.deskclock.provider.Alarm
import com.android.deskclock.uidata.TabListener
import com.android.deskclock.uidata.UiDataModel
import com.android.deskclock.widget.toast.SnackbarManager

import com.google.android.material.snackbar.Snackbar
import com.google.android.material.bottomnavigation.BottomNavigationView

/**
 * The main activity of the application which displays 4 different tabs contains alarms, world
 * clocks, timers and a stopwatch.
 */
class DeskClock : BaseActivity(), FabContainer, AlarmLabelDialogHandler {
    /** Coordinates handling of context menu items.  */
    private val mOptionsMenuManager = OptionsMenuManager()

    /** Shrinks the [.mFab], [.mLeftButton] and [.mRightButton] to nothing.  */
    private val mHideAnimation = AnimatorSet()

    /** Grows the [.mFab], [.mLeftButton] and [.mRightButton] to natural sizes.  */
    private val mShowAnimation = AnimatorSet()

    /** Hides, updates, and shows only the [.mFab]; the buttons are untouched.  */
    private val mUpdateFabOnlyAnimation = AnimatorSet()

    /** Hides, updates, and shows only the [.mLeftButton] and [.mRightButton].  */
    private val mUpdateButtonsOnlyAnimation = AnimatorSet()

    /** Updates the user interface to reflect the selected tab from the backing model.  */
    private val mTabChangeWatcher: TabListener = TabChangeWatcher()

    /** Shows/hides a snackbar explaining which setting is suppressing alarms from firing.  */
    private val mSilentSettingChangeWatcher: OnSilentSettingsListener = SilentSettingChangeWatcher()

    /** Displays a snackbar explaining why alarms may not fire or may fire silently.  */
    private var mShowSilentSettingSnackbarRunnable: Runnable? = null

    /** The view to which snackbar items are anchored.  */
    private lateinit var mSnackbarAnchor: View

    /** The single floating-action button shared across all tabs in the user interface.  */
    private lateinit var mFab: ImageView

    /** The button left of the [.mFab] shared across all tabs in the user interface.  */
    private lateinit var mLeftButton: Button

    /** The button right of the [.mFab] shared across all tabs in the user interface.  */
    private lateinit var mRightButton: Button

    /** Creates, caches, and switches between the tab fragments. */
    private lateinit var mFragmentUtils: FragmentUtils

    /** The view that displays the current tab's title */
    private lateinit var mTitleView: TextView

    /** The bottom navigation bar */
    private lateinit var mBottomNavigation: BottomNavigationView

    /** `true` when a settings change necessitates recreating this activity.  */
    private var mRecreateActivity = false

    override fun onNewIntent(newIntent: Intent) {
        super.onNewIntent(newIntent)

        // Fragments may query the latest intent for information, so update the intent.
        setIntent(newIntent)
    }

    protected override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContentView(R.layout.desk_clock)
        mSnackbarAnchor = findViewById(R.id.content)
        checkPowerOffAlarmPermission()

        // Configure the toolbar.
        val toolbar: Toolbar = findViewById(R.id.toolbar) as Toolbar
        setSupportActionBar(toolbar)

        val actionBar: ActionBar? = getSupportActionBar()
        actionBar?.setDisplayShowTitleEnabled(false)

        // Configure the menu item controllers add behavior to the toolbar.
        mOptionsMenuManager.addMenuItemController(
                NightModeMenuItemController(this), SettingsMenuItemController(this))
        mOptionsMenuManager.addMenuItemController(
                *MenuItemControllerFactory.buildMenuItemControllers(this))

        // Inflate the menu during creation to avoid a double layout pass. Otherwise, the menu
        // inflation occurs *after* the initial draw and a second layout pass adds in the menu.
        onCreateOptionsMenu(toolbar.getMenu())

        // Configure the buttons shared by the tabs.
        mFab = findViewById(R.id.fab) as ImageView
        mLeftButton = findViewById(R.id.left_button) as Button
        mRightButton = findViewById(R.id.right_button) as Button

        mFab.setOnClickListener { selectedDeskClockFragment.onFabClick(mFab) }
        mLeftButton.setOnClickListener {
            selectedDeskClockFragment.onLeftButtonClick(mLeftButton)
        }
        mRightButton.setOnClickListener {
            selectedDeskClockFragment.onRightButtonClick(mRightButton)
        }

        val duration: Long = UiDataModel.uiDataModel.shortAnimationDuration

        val hideFabAnimation = AnimatorUtils.getScaleAnimator(mFab, 1f, 0f)
        val showFabAnimation = AnimatorUtils.getScaleAnimator(mFab, 0f, 1f)

        val leftHideAnimation = AnimatorUtils.getScaleAnimator(mLeftButton, 1f, 0f)
        val rightHideAnimation = AnimatorUtils.getScaleAnimator(mRightButton, 1f, 0f)
        val leftShowAnimation = AnimatorUtils.getScaleAnimator(mLeftButton, 0f, 1f)
        val rightShowAnimation = AnimatorUtils.getScaleAnimator(mRightButton, 0f, 1f)

        hideFabAnimation.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                selectedDeskClockFragment.onUpdateFab(mFab)
            }
        })

        leftHideAnimation.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                selectedDeskClockFragment.onUpdateFabButtons(mLeftButton, mRightButton)
            }
        })

        // Build the reusable animations that hide and show the fab and left/right buttons.
        // These may be used independently or be chained together.
        mHideAnimation
                .setDuration(duration)
                .play(hideFabAnimation)
                .with(leftHideAnimation)
                .with(rightHideAnimation)

        mShowAnimation
                .setDuration(duration)
                .play(showFabAnimation)
                .with(leftShowAnimation)
                .with(rightShowAnimation)

        // Build the reusable animation that hides and shows only the fab.
        mUpdateFabOnlyAnimation
                .setDuration(duration)
                .play(showFabAnimation)
                .after(hideFabAnimation)

        // Build the reusable animation that hides and shows only the buttons.
        mUpdateButtonsOnlyAnimation
                .setDuration(duration)
                .play(leftShowAnimation)
                .with(rightShowAnimation)
                .after(leftHideAnimation)
                .after(rightHideAnimation)

        mFragmentUtils = FragmentUtils(this)

        mBottomNavigation = findViewById(R.id.bottom_view)
        // Mirror changes made to the selected tab into UiDataModel.
        mBottomNavigation.setOnItemSelectedListener { item ->
            val selectedTab = UiDataModel.Tab.values().firstOrNull { it.pageResId == item.itemId }
                    ?: return@setOnItemSelectedListener false
            val currentTab = UiDataModel.uiDataModel.selectedTab
            val current = mFragmentUtils.getDeskClockFragment(currentTab)
            val target = mFragmentUtils.getDeskClockFragment(selectedTab)
            val currentVisibility = current.getFabTargetVisibility()
            val targetVisibility = target.getFabTargetVisibility()
            if (currentVisibility != targetVisibility) {
                if (targetVisibility == View.VISIBLE) mShowAnimation.start()
                else mHideAnimation.start()
            }
            UiDataModel.uiDataModel.selectedTab = selectedTab
            true
        }
        mTitleView = findViewById(R.id.title_view)

        // Honor changes to the selected tab from outside entities.
        UiDataModel.uiDataModel.addTabListener(mTabChangeWatcher)
    }

    override fun onStart() {
        DataModel.dataModel.addSilentSettingsListener(mSilentSettingChangeWatcher)
        DataModel.dataModel.isApplicationInForeground = true
        super.onStart()
    }

    override fun onResume() {
        super.onResume()

        // Honor the selected tab stored in UiDataModel.
        updateCurrentTab()
    }

    override fun onPostResume() {
        super.onPostResume()

        if (mRecreateActivity) {
            mRecreateActivity = false
        }
    }

    override fun onStop() {
        DataModel.dataModel.removeSilentSettingsListener(mSilentSettingChangeWatcher)
        if (!isChangingConfigurations()) {
            DataModel.dataModel.isApplicationInForeground = false
        }

        super.onStop()
    }

    override fun onDestroy() {
        UiDataModel.uiDataModel.removeTabListener(mTabChangeWatcher)
        super.onDestroy()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        mOptionsMenuManager.onCreateOptionsMenu(menu)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        super.onPrepareOptionsMenu(menu)
        mOptionsMenuManager.onPrepareOptionsMenu(menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return mOptionsMenuManager.onOptionsItemSelected(item) || super.onOptionsItemSelected(item)
    }

    /**
     * Called by the LabelDialogFormat class after the dialog is finished.
     */
    override fun onDialogLabelSet(alarm: Alarm, label: String, tag: String) {
        val frag: Fragment? = supportFragmentManager.findFragmentByTag(tag)
        if (frag is AlarmClockFragment) {
            frag.setLabel(alarm, label)
        }
    }

    /**
     * Listens for keyboard activity for the tab fragments to handle if necessary. A tab may want to
     * respond to key presses even if they are not currently focused.
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        return (selectedDeskClockFragment.onKeyDown(keyCode, event) ||
                super.onKeyDown(keyCode, event))
    }

    override fun updateFab(@UpdateFabFlag updateType: Int) {
        val f = selectedDeskClockFragment

        when (updateType and FabContainer.FAB_ANIMATION_MASK) {
            FabContainer.FAB_SHRINK_AND_EXPAND -> mUpdateFabOnlyAnimation.start()
            FabContainer.FAB_IMMEDIATE -> f.onUpdateFab(mFab)
            FabContainer.FAB_MORPH -> f.onMorphFab(mFab)
        }
        when (updateType and FabContainer.FAB_REQUEST_FOCUS_MASK) {
            FabContainer.FAB_REQUEST_FOCUS -> mFab.requestFocus()
        }
        when (updateType and FabContainer.BUTTONS_ANIMATION_MASK) {
            FabContainer.BUTTONS_IMMEDIATE -> f.onUpdateFabButtons(mLeftButton, mRightButton)
            FabContainer.BUTTONS_SHRINK_AND_EXPAND -> mUpdateButtonsOnlyAnimation.start()
        }
        when (updateType and FabContainer.BUTTONS_DISABLE_MASK) {
            FabContainer.BUTTONS_DISABLE -> {
                mLeftButton.isClickable = false
                mRightButton.isClickable = false
            }
        }
        when (updateType and FabContainer.FAB_AND_BUTTONS_SHRINK_EXPAND_MASK) {
            FabContainer.FAB_AND_BUTTONS_SHRINK -> mHideAnimation.start()
            FabContainer.FAB_AND_BUTTONS_EXPAND -> mShowAnimation.start()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        // Recreate the activity if any settings have been changed
        if (requestCode == SettingsMenuItemController.REQUEST_CHANGE_SETTINGS &&
                resultCode == RESULT_OK) {
            mRecreateActivity = true
        }
    }

    /**
     * Configure the selected navigation item and fragment to display UiDataModel's selected tab.
     */
    private fun checkPowerOffAlarmPermission() {
        if (checkSelfPermission(POWER_OFF_ALARM_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(POWER_OFF_ALARM_PERMISSION), POWER_OFF_ALARM_REQUEST_CODE)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == POWER_OFF_ALARM_REQUEST_CODE) {
            LogUtils.i("Power off alarm permission request completed")
        }
    }

    private fun updateCurrentTab() {
        // Fetch the selected tab from the source of truth: UiDataModel.
        val selectedTab: UiDataModel.Tab = UiDataModel.uiDataModel.selectedTab

        // Update the selected tab in the mBottomNavigation if it does not agree with UiDataModel.
        mBottomNavigation.selectedItemId = selectedTab.pageResId
        mTitleView.setText(selectedTab.labelResId)

        mFragmentUtils.showFragment(selectedTab)
    }

    /**
     * @return the DeskClockFragment that is currently selected according to UiDataModel
     */
    private val selectedDeskClockFragment: DeskClockFragment
        get() = mFragmentUtils.getCurrentFragment()

    /**
     * @return a Snackbar that displays the message with the given id for 5 seconds
     */
    private fun createSnackbar(@StringRes messageId: Int): Snackbar {
        return Snackbar.make(mSnackbarAnchor, messageId, 5000)
    }

    /**
     * Shows/hides a snackbar as silencing settings are enabled/disabled.
     */
    private inner class SilentSettingChangeWatcher : OnSilentSettingsListener {
        override fun onSilentSettingsChange(
            before: DataModel.SilentSetting?,
            after: DataModel.SilentSetting?
        ) {
            if (mShowSilentSettingSnackbarRunnable != null) {
                mSnackbarAnchor.removeCallbacks(mShowSilentSettingSnackbarRunnable)
                mShowSilentSettingSnackbarRunnable = null
            }

            if (after == null) {
                SnackbarManager.dismiss()
            } else {
                mShowSilentSettingSnackbarRunnable = ShowSilentSettingSnackbarRunnable(after)
                mSnackbarAnchor.postDelayed(mShowSilentSettingSnackbarRunnable,
                        DateUtils.SECOND_IN_MILLIS)
            }
        }
    }

    /**
     * Displays a snackbar that indicates a system setting is currently silencing alarms.
     */
    private inner class ShowSilentSettingSnackbarRunnable(
        private val mSilentSetting: DataModel.SilentSetting
    ) : Runnable {
        override fun run() {
            // Create a snackbar with a message explaining the setting that is silencing alarms.
            val snackbar: Snackbar = createSnackbar(mSilentSetting.labelResId)

            // Set the associated corrective action if one exists.
            if (mSilentSetting.isActionEnabled(this@DeskClock)) {
                val actionResId: Int = mSilentSetting.actionResId
                snackbar.setAction(actionResId, mSilentSetting.actionListener)
            }

            SnackbarManager.show(snackbar)
        }
    }

    /**
     * As the model reports changes to the selected tab, update the user interface.
     */
    private inner class TabChangeWatcher : TabListener {
        override fun selectedTabChanged(
            oldSelectedTab: UiDataModel.Tab,
            newSelectedTab: UiDataModel.Tab
        ) {
            // Update navigation and fragment visibility to agree with the model.
            updateCurrentTab()

            // Avoid sending events for the initial tab selection on launch and re-selecting a tab
            // after a configuration change.
            if (DataModel.dataModel.isApplicationInForeground) {
                when (newSelectedTab) {
                    UiDataModel.Tab.ALARMS -> {
                        Events.sendAlarmEvent(R.string.action_show, R.string.label_deskclock)
                    }
                    UiDataModel.Tab.CLOCKS -> {
                        Events.sendClockEvent(R.string.action_show, R.string.label_deskclock)
                    }
                    UiDataModel.Tab.TIMERS -> {
                        Events.sendTimerEvent(R.string.action_show, R.string.label_deskclock)
                    }
                    UiDataModel.Tab.STOPWATCH -> {
                        Events.sendStopwatchEvent(R.string.action_show, R.string.label_deskclock)
                    }
                }
            }

            // If the hide animation has already completed, the buttons must be updated now when the
            // new tab is known. Otherwise they are updated at the end of the hide animation.
            if (!mHideAnimation.isStarted) {
                supportFragmentManager.executePendingTransactions()
                updateFab(FabContainer.FAB_AND_BUTTONS_IMMEDIATE)
            }
        }
    }
}

private const val POWER_OFF_ALARM_PERMISSION = "org.codeaurora.permission.POWER_OFF_ALARM"
private const val POWER_OFF_ALARM_REQUEST_CODE = 1
