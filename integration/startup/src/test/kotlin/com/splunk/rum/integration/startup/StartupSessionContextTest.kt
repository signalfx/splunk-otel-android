/*
 * Copyright 2026 Splunk Inc.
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

package com.splunk.rum.integration.startup

import com.splunk.rum.agent.common.otel.internal.SdkAssignedSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
class StartupSessionContextTest {

    @Test
    fun delayedFirstDrawKeepsTheFirstForegroundSession() {
        val context = StartupSessionContext()

        context.onForeground(null)
        context.onSessionCreated(SdkAssignedSession("A", null))
        context.onSessionCreated(SdkAssignedSession("B", "A")) // A rotated before first draw.

        assertEquals(SdkAssignedSession("A", null), context.sessionForStart())
        context.onStartReported(SdkAssignedSession("A", null))
        assertNull(context.sessionForStart())

        context.onForeground(SdkAssignedSession("B", "A"))
        assertEquals(SdkAssignedSession("B", "A"), context.sessionForStart())
    }

    @Test
    fun abandonedAttemptCannotGiveItsSessionToALaterLaunch() {
        val context = StartupSessionContext()

        context.onForeground(SdkAssignedSession("A", null))
        context.onBackground()
        assertNull(context.sessionForStart())

        context.onForeground(null)
        context.onSessionCreated(SdkAssignedSession("B", null))
        assertEquals(SdkAssignedSession("B", null), context.sessionForStart())
    }

    @Test
    fun reportingAnEarlierCachedStartKeepsTheLaterForegroundSession() {
        val context = StartupSessionContext()
        val first = SdkAssignedSession("A", null)
        val second = SdkAssignedSession("B", "A")

        context.onForeground(first)
        context.onBackground()
        context.onForeground(second)
        context.onStartReported(first)

        assertEquals(second, context.sessionForStart())
        context.onStartReported(second)
        assertNull(context.sessionForStart())
    }
}
