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

package com.splunk.rum.integration.webview

import android.annotation.SuppressLint
import android.app.Instrumentation
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Reads the session through the JavaScript bridge, the same way Browser RUM does. */
@RunWith(AndroidJUnit4::class)
class WebViewSessionBridgeTest {

    private val instrumentation: Instrumentation
        get() = InstrumentationRegistry.getInstrumentation()

    private var webView: WebView? = null

    @After
    fun tearDown() {
        instrumentation.runOnMainSync { webView?.destroy() }
        webView = null
    }

    @Test
    fun noSessionReturnsEmptyIdAndUndefinedMetadata() {
        // The SDK is not installed in this process, so the real bridge has no session to report.
        loadPage { WebViewNativeBridge.instance.integrateWithBrowserRum(it) }

        assertEquals(NO_SESSION, readSession())
    }

    @Test
    fun sessionPresentReturnsIdAndMetadata() {
        loadPage { it.addJavascriptInterface(NativeRumSessionId({ "A" }, { "metadata-A" }), BRIDGE_NAME) }

        assertEquals(session("A", "metadata-A"), readSession())
    }

    @Test
    fun bridgeRereadsSessionAfterItEndsAndTheNextOneStarts() {
        val id = AtomicReference<String?>("A")
        val metadata = AtomicReference<String?>("metadata-A")
        loadPage { it.addJavascriptInterface(NativeRumSessionId(id::get, metadata::get), BRIDGE_NAME) }

        assertEquals(session("A", "metadata-A"), readSession())

        id.set(null)
        metadata.set(null)
        assertEquals(NO_SESSION, readSession())

        id.set("B")
        metadata.set("metadata-B")
        assertEquals(session("B", "metadata-B"), readSession())
    }

    /** Creates a WebView, lets [setUp] register the bridge, and waits for a blank page to load. */
    @SuppressLint("SetJavaScriptEnabled")
    private fun loadPage(setUp: (WebView) -> Unit) {
        val pageFinished = CountDownLatch(1)
        instrumentation.runOnMainSync {
            val testWebView = WebView(instrumentation.targetContext).also { webView = it }
            testWebView.settings.javaScriptEnabled = true
            // A JavaScript interface is only visible to pages loaded after it is added.
            setUp(testWebView)
            testWebView.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    pageFinished.countDown()
                }
            }
            testWebView.loadUrl("about:blank")
        }
        assertTrue("WebView did not finish loading", pageFinished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
    }

    /** Returns the JSON result of [READ_SESSION_SCRIPT]. */
    private fun readSession(): String {
        val scriptFinished = CountDownLatch(1)
        val result = AtomicReference<String>()
        instrumentation.runOnMainSync {
            requireNotNull(webView).evaluateJavascript(READ_SESSION_SCRIPT) { value ->
                result.set(value)
                scriptFinished.countDown()
            }
        }
        assertTrue(
            "WebView did not return a JavaScript result",
            scriptFinished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        )
        return result.get()
    }

    private companion object {
        const val BRIDGE_NAME = "SplunkRumNative"
        const val TIMEOUT_SECONDS = 15L

        // An undefined array element is serialized as null, so typeof is read separately.
        const val READ_SESSION_SCRIPT =
            "[SplunkRumNative.getNativeSessionId(), typeof SplunkRumNative.getNativeSessionMetadata(), " +
                "SplunkRumNative.getNativeSessionMetadata()]"

        const val NO_SESSION = """["","undefined",null]"""

        fun session(id: String, metadata: String) = """["$id","string","$metadata"]"""
    }
}
