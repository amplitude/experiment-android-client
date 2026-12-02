package com.amplitude.experiment.util

import okio.IOException
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

internal class FetchException(
    val statusCode: Int,
    message: String,
    private val retryAfter: String? = null,
) : IOException(message) {
    fun retryAfterMillis(nowMillis: Long = System.currentTimeMillis()): Long? {
        val value = retryAfter?.trim() ?: return null
        if (value.isNotEmpty() && value.all(Char::isDigit)) {
            val seconds = value.toLongOrNull() ?: return Long.MAX_VALUE
            return if (seconds > Long.MAX_VALUE / 1000) Long.MAX_VALUE else seconds * 1000
        }
        val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("GMT")
        format.isLenient = false
        val position = ParsePosition(0)
        val date = format.parse(value, position) ?: return null
        if (position.index != value.length) return null
        return (date.time - nowMillis).coerceAtLeast(0)
    }
}
