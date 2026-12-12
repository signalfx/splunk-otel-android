/*
 * Copyright 2024 Splunk Inc.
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

package com.splunk.rum.agent.common.otel.span

import com.splunk.rum.agent.common.storage.IAgentStorage
import com.splunk.rum.agent.common.storage.StoredEndpointConfig
import com.splunk.rum.common.job.IJobManager
import com.splunk.rum.common.job.JobIdStorage
import com.splunk.rum.common.job.JobResult
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`

class AndroidSpanExporterTest {

    @Test
    fun `spans buffer without an endpoint and valid data flushes without a foreground callback`() {
        val storage = mock(IAgentStorage::class.java)
        val jobManager = mock(IJobManager::class.java)
        val jobIdStorage = mock(JobIdStorage::class.java)
        val ids = mutableListOf("previously-buffered")
        `when`(storage.getBufferedSpanIds()).thenReturn(ids)
        doAnswer {
            ids += it.getArgument<String>(0)
            Unit
        }.`when`(storage).addBufferedSpanId(anyString())

        val exporter = AndroidSpanExporter(storage, jobManager, jobIdStorage)
        val provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()
        val tracer = provider.get("test")
        try {
            tracer.spanBuilder("buffered").startSpan().end()
            assertEquals(2, ids.size)
            val bufferedId = ids.last()
            verifyNoInteractions(jobManager)
            `when`(storage.readEndpointConfig()).thenReturn(StoredEndpointConfig("https://example.com", null, null))
            val scheduled = mutableListOf<String>()
            doAnswer {
                scheduled += it.getArgument<UploadOtelSpanData>(0).id
                JobResult.Success
            }.`when`(jobManager).scheduleJob(any<UploadOtelSpanData>() ?: UploadOtelSpanData("unused", jobIdStorage))
            tracer.spanBuilder("ready").startSpan().end()

            assertEquals(3, scheduled.size)
            assertEquals(listOf("previously-buffered", bufferedId), scheduled.drop(1))
            verify(storage, times(1)).setBufferedSpanIds(emptyList())
        } finally {
            provider.close()
        }
    }
}
