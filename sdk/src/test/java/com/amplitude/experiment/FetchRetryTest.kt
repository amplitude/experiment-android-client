package com.amplitude.experiment

import com.amplitude.experiment.util.MockStorage
import com.amplitude.experiment.util.jitteredBackoffDelay
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

class FetchRetryTest {
    @Test
    fun `background retries stop after a later non-retryable response`() =
        withFixture { fixture ->
            fixture.server.enqueue(MockResponse().setResponseCode(500))
            fixture.server.enqueue(MockResponse().setResponseCode(400))
            fixture.server.enqueue(MockResponse().setBody("{}"))

            fixture.expectFetchFailure()
            fixture.takeRequest()
            fixture.takeRequest()
            Thread.sleep(100)

            assertEquals(2, fixture.server.requestCount)
            assertEquals(1, fixture.executor.delays.size)
            assertTrue(fixture.executor.delays.single() in 400L..600L)
        }

    @Test
    fun `short Retry-After delta seconds controls next attempt`() =
        withFixture { fixture ->
            fixture.server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "2"))
            fixture.server.enqueue(MockResponse().setBody("{}"))

            fixture.expectFetchFailure()
            fixture.takeRequest()
            fixture.takeRequest()

            assertEquals(2000L, fixture.executor.delays.single())
        }

    @Test
    fun `short Retry-After HTTP date controls next attempt`() =
        withFixture { fixture ->
            val dateFormat = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            dateFormat.timeZone = TimeZone.getTimeZone("GMT")
            val retryAt = dateFormat.format(Date(System.currentTimeMillis() + 3000))
            fixture.server.enqueue(MockResponse().setResponseCode(503).addHeader("Retry-After", retryAt))
            fixture.server.enqueue(MockResponse().setBody("{}"))

            fixture.expectFetchFailure()
            fixture.takeRequest()
            fixture.takeRequest()

            assertTrue(fixture.executor.delays.single() in 1000L..3000L)
        }

    @Test
    fun `Retry-After beyond maximum backoff stops retries`() =
        withFixture { fixture ->
            fixture.server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "11"))

            fixture.expectFetchFailure()
            fixture.takeRequest()

            assertTrue(fixture.executor.delays.isEmpty())
            assertEquals(1, fixture.server.requestCount)
        }

    @Test
    fun `jitter stays within twenty percent and respects cap`() {
        assertEquals(400L, jitteredBackoffDelay(500, 10000, 0.0))
        assertEquals(500L, jitteredBackoffDelay(500, 10000, 0.5))
        assertTrue(jitteredBackoffDelay(500, 10000, 0.999) in 500L..600L)
        assertEquals(10000L, jitteredBackoffDelay(10000, 10000, 0.999))
    }

    @Test
    fun `replacing retry cancels the call already in flight`() =
        withFixture(immediateRetry = false) { fixture ->
            fixture.server.enqueue(MockResponse().setResponseCode(500))
            fixture.server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            fixture.server.enqueue(MockResponse().setBody("{}"))

            fixture.expectFetchFailure()
            fixture.takeRequest()
            fixture.takeRequest()

            fixture.client.fetch(ExperimentUser(userId = "replacement")).get(5, TimeUnit.SECONDS)
            fixture.takeRequest()

            assertTrue(fixture.factory.calls[1].isCanceled())
        }

    private fun withFixture(
        immediateRetry: Boolean = true,
        test: (Fixture) -> Unit,
    ) {
        val fixture = Fixture(immediateRetry)
        try {
            test(fixture)
        } finally {
            fixture.close()
        }
    }

    private class Fixture(immediateRetry: Boolean) : AutoCloseable {
        val server = MockWebServer().apply { start() }
        val factory = RecordingCallFactory(OkHttpClient())
        val executor = RecordingExecutor(immediateRetry)
        val client =
            DefaultExperimentClient(
                "test-key",
                ExperimentConfig
                    .builder()
                    .serverUrl(server.url("/").toString())
                    .callFactory(factory)
                    .retryFetchOnFailure(true)
                    .build(),
                OkHttpClient(),
                MockStorage(),
                executor,
            )

        fun expectFetchFailure() {
            try {
                client.fetch(ExperimentUser(userId = "test-user")).get(5, TimeUnit.SECONDS)
                fail("Expected the first fetch to fail")
            } catch (_: ExecutionException) {
                // The caller receives the first failure while retries continue.
            }
        }

        fun takeRequest() = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))

        override fun close() {
            executor.shutdownNow()
            server.shutdown()
        }
    }

    private class RecordingCallFactory(private val delegate: OkHttpClient) : Call.Factory {
        val calls = CopyOnWriteArrayList<Call>()

        override fun newCall(request: Request): Call = delegate.newCall(request).also { calls += it }
    }

    private class RecordingExecutor(private val immediateRetry: Boolean) : ScheduledThreadPoolExecutor(4) {
        val delays = CopyOnWriteArrayList<Long>()

        override fun schedule(
            command: Runnable,
            delay: Long,
            unit: TimeUnit,
        ): ScheduledFuture<*> {
            if (delay > 0) delays += unit.toMillis(delay)
            return super.schedule(command, if (immediateRetry) 0 else delay, unit)
        }
    }
}
