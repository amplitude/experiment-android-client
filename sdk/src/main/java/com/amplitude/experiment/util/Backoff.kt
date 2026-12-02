package com.amplitude.experiment.util

import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.random.Random

internal fun ScheduledExecutorService.backoff(
    config: BackoffConfig,
    initialDelay: Long,
    retryDelay: (Exception, Long) -> Long?,
    function: () -> Unit,
) = Backoff(config, this, retryDelay).apply {
    start(initialDelay, function)
}

internal fun jitteredBackoffDelay(
    delay: Long,
    max: Long,
    random: Double = Random.nextDouble(),
): Long = min((delay * (0.8 + random * 0.4)).toLong(), max)

internal data class BackoffConfig(
    val attempts: Long,
    val min: Long,
    val max: Long,
    val scalar: Float,
)

internal class Backoff constructor(
    private val config: BackoffConfig,
    private val executorService: ScheduledExecutorService,
    private val retryDelay: (Exception, Long) -> Long?,
) {
    private val lock = Any()
    private var started = false

    @Volatile private var cancelled = false
    private var future: Future<*>? = null

    fun start(
        initialDelay: Long,
        function: () -> Unit,
    ) = synchronized(lock) {
        if (started) {
            return
        }
        started = true
        backoff(0, config.min, initialDelay, function)
    }

    fun cancel() =
        synchronized(lock) {
            if (!cancelled) {
                cancelled = true
                future?.cancel(true)
            }
        }

    private fun backoff(
        attempt: Int,
        baseDelay: Long,
        delay: Long,
        function: () -> Unit,
    ): Unit =
        synchronized(lock) {
            if (cancelled) return
            future =
                executorService.schedule(
                    {
                        if (cancelled) {
                            return@schedule
                        }
                        try {
                            function.invoke()
                        } catch (e: Exception) {
                            // Retry the request function
                            val nextAttempt = attempt + 1
                            if (!cancelled && nextAttempt < config.attempts) {
                                val nextBaseDelay = min(baseDelay * config.scalar, config.max.toFloat()).toLong()
                                val nextDelay = retryDelay(e, nextBaseDelay)
                                if (nextDelay != null) {
                                    backoff(nextAttempt, nextBaseDelay, nextDelay, function)
                                }
                            }
                        }
                    },
                    delay, TimeUnit.MILLISECONDS,
                )
        }
}
