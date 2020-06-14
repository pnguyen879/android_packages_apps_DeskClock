/*
 * Copyright (C) 2016 The Android Open Source Project
 * Copyright (C) 2020 The LineageOS Project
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

import android.util.ArrayMap
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import com.android.deskclock.uidata.UiDataModel

/**
 * This class produces the DeskClockFragments that are the content of the DeskClock tabs.
 * It presents the tabs in LTR and RTL order depending on the text layout direction for the
 * current locale. To prevent issues when switching between LTR and RTL, fragments are registered
 * with the manager using position-independent tags, which is an important departure from
 * FragmentPagerAdapter.
 */
class FragmentUtils(private val deskClock: DeskClock) {
    /** The manager into which fragments are added. */
    private val fragmentManager: FragmentManager = deskClock.supportFragmentManager
    /** A fragment cache that can be accessed before {@link #instantiateItem} is called. */
    private val fragmentCache = ArrayMap<UiDataModel.Tab, DeskClockFragment>(
            UiDataModel.uiDataModel.tabCount)
    /** The current fragment displayed to the user. */
    private lateinit var currentPrimaryItem: DeskClockFragment

    fun getDeskClockFragment(tab: UiDataModel.Tab): DeskClockFragment {
        // First check the local cache for the fragment.
        fragmentCache[tab]?.let { return it }

        // Next check the fragment manager; relevant when app is rebuilt after locale changes
        // because this adapter will be new and the local cache will be empty, but the fragment
        // manager will retain the Fragments built on original application launch.
        var fragment = fragmentManager.findFragmentByTag(tab.name) as? DeskClockFragment
        if (fragment != null) {
            fragment.setFabContainer(deskClock)
            fragmentCache[tab] = fragment
            return fragment
        }

        // Otherwise, build the fragment from scratch.
        fragment = Fragment.instantiate(deskClock, tab.fragmentClassName) as DeskClockFragment
        fragment.setFabContainer(deskClock)
        fragmentManager.beginTransaction()
                .add(R.id.fragment_container, fragment, tab.name)
                .commit()
        fragmentCache[tab] = fragment
        return fragment
    }

    fun hideAllFragments() {
        val transaction = fragmentManager.beginTransaction()
        UiDataModel.Tab.values().forEach { tab ->
            fragmentManager.findFragmentByTag(tab.name)?.let { transaction.hide(it) }
        }
        transaction.commit()
    }

    fun showFragment(tab: UiDataModel.Tab) {
        hideAllFragments()
        val fragment = getDeskClockFragment(tab)
        fragmentManager.beginTransaction().show(fragment).commit()
        currentPrimaryItem = fragment
    }

    fun getCurrentFragment(): DeskClockFragment = currentPrimaryItem
}
