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

package com.splunk.rum.agent.common.otel.internal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SdkAssignedSessionTest {

    @Test
    fun `both internal session attributes give the assigned session`() {
        assertEquals(
            SdkAssignedSession("session-b", "session-a"),
            SdkAssignedSession.resolveSessionAssignment("session-b", "session-a")
        )
        assertEquals(
            SdkAssignedSession("session-a", null),
            SdkAssignedSession.resolveSessionAssignment("session-a", "")
        )
    }

    @Test
    fun `an empty session ID means no session was assigned`() {
        assertNull(SdkAssignedSession.resolveSessionAssignment("", ""))
        assertFalse(SdkAssignedSession.isSessionAssignmentMissing("", ""))
        assertFalse(SdkAssignedSession.isSessionAssignmentMissing("", null))
    }

    @Test
    fun `a missing internal session attribute means the session is unknown`() {
        assertNull(SdkAssignedSession.resolveSessionAssignment(null, null))
        assertNull(SdkAssignedSession.resolveSessionAssignment("session-a", null))
        assertTrue(SdkAssignedSession.isSessionAssignmentMissing(null, null))
        assertTrue(SdkAssignedSession.isSessionAssignmentMissing("session-a", null))
    }
}
