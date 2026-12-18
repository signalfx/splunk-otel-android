/*
 * Copyright 2025 Splunk Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.splunk.rum.integration.agent.api.subprocess

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowApplication

@RunWith(AndroidJUnit4::class)
class SubprocessDetectorTest {

    private lateinit var application: Application
    private var previousProcessName: String? = null

    @Before
    fun setUp() {
        application = ApplicationProvider.getApplicationContext()
        previousProcessName = Application.getProcessName()
    }

    @After
    fun tearDown() {
        ShadowApplication.setProcessName(previousProcessName)
    }

    @Test
    fun `the process of the application is the main process`() {
        application.applicationInfo.processName = application.packageName
        ShadowApplication.setProcessName(application.packageName)

        assertTrue(SubprocessDetector.isMainProcess(application))
    }

    @Test
    fun `a process declared with android process is not the main process`() {
        application.applicationInfo.processName = application.packageName
        ShadowApplication.setProcessName("${application.packageName}:remote")

        assertFalse(SubprocessDetector.isMainProcess(application))
    }

    @Test
    fun `the main process is the process declared for the application`() {
        application.applicationInfo.processName = "${application.packageName}.main"
        ShadowApplication.setProcessName("${application.packageName}.main")

        assertTrue(SubprocessDetector.isMainProcess(application))

        ShadowApplication.setProcessName(application.packageName)

        assertFalse(SubprocessDetector.isMainProcess(application))
    }

    @Test
    fun `a process with an unknown name is not the main process`() {
        application.applicationInfo.processName = application.packageName

        ShadowApplication.setProcessName(null)
        assertFalse("no name", SubprocessDetector.isMainProcess(application))

        ShadowApplication.setProcessName("")
        assertFalse("empty name", SubprocessDetector.isMainProcess(application))
    }
}
