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
import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.util.Log
import android.webkit.WebView
import android.webkit.WebViewClient
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class WebViewSessionBridgeTest : Instrumentation() {

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val status = Bundle().apply {
            putString("class", javaClass.name)
            putString("test", "noSessionReturnsEmptyIdAndUndefinedMetadata")
            putInt("numtests", 1)
            putInt("current", 1)
        }
        sendStatus(1, status)
        try {
            noSessionReturnsEmptyIdAndUndefinedMetadata()
            sendStatus(0, status)
        } catch (failure: Throwable) {
            status.putString("stack", Log.getStackTraceString(failure))
            sendStatus(-2, status)
        } finally {
            finish(Activity.RESULT_OK, Bundle())
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun noSessionReturnsEmptyIdAndUndefinedMetadata() {
        val scriptFinished = CountDownLatch(1)
        val result = AtomicReference<String>()
        var webView: WebView? = null

        try {
            runOnMainSync {
                val testWebView = WebView(targetContext).also { webView = it }
                testWebView.settings.javaScriptEnabled = true
                WebViewNativeBridge.instance.integrateWithBrowserRum(testWebView)
                testWebView.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String) {
                        view.evaluateJavascript(
                            "[SplunkRumNative.getNativeSessionId(), typeof SplunkRumNative.getNativeSessionMetadata()]"
                        ) { value ->
                            result.set(value)
                            scriptFinished.countDown()
                        }
                    }
                }
                testWebView.loadUrl("about:blank")
            }

            check(scriptFinished.await(15, TimeUnit.SECONDS)) { "WebView did not return a JavaScript result" }
            val actual = result.get()
            check(actual == """["","undefined"]""") { "Expected an empty ID and undefined metadata, got $actual" }
        } finally {
            runOnMainSync { webView?.destroy() }
        }
    }
}
