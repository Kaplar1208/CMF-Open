package dev.cmfcompanion.runtime

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.time.Instant
import java.time.ZoneId
import java.time.chrono.IsoChronology
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.FormatStyle
import java.util.Locale

/**
 * Small stand-in for `Intl.DateTimeFormat`, which QuickJS lacks. Covers the options store apps
 * use (timeZone, weekday, year, month, day, hour, minute, second, hour12, dateStyle, timeStyle,
 * timeZoneName). Output follows browser shapes closely but not byte for byte.
 */
object DateFormat {
    fun zoneOk(name: String): Boolean = runCatching { ZoneId.of(name) }.isSuccess

    fun zone(): String = ZoneId.systemDefault().id

    /** [kind] is `date`, `time` or `both`: what to show when the options name no field. */
    fun format(epochMs: Double, localeTag: String, optsJson: String, kind: String): String {
        if (epochMs.isNaN()) return "Invalid Date"
        val o = runCatching { Json.parseToJsonElement(optsJson) as JsonObject }.getOrElse { JsonObject(emptyMap()) }
        fun s(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull
        val locale = if (localeTag.isBlank()) Locale.getDefault() else Locale.forLanguageTag(localeTag)
        val zone = s("timeZone")?.let { ZoneId.of(it) } ?: ZoneId.systemDefault()
        val t = Instant.ofEpochMilli(epochMs.toLong()).atZone(zone)

        val dateStyle = s("dateStyle")?.let(::style)
        val timeStyle = s("timeStyle")?.let(::style)
        if (dateStyle != null || timeStyle != null) {
            val f = when {
                dateStyle != null && timeStyle != null -> DateTimeFormatter.ofLocalizedDateTime(dateStyle, timeStyle)
                dateStyle != null -> DateTimeFormatter.ofLocalizedDate(dateStyle)
                else -> DateTimeFormatter.ofLocalizedTime(timeStyle!!)
            }
            return f.withLocale(locale).format(t)
        }

        val fields = listOf("weekday", "era", "year", "month", "day", "hour", "minute", "second", "timeZoneName")
        val opts = if (fields.any { o[it] != null }) {
            fields.associateWith { s(it) }.filterValues { it != null }.mapValues { it.value!! }
        } else {
            val date = mapOf("year" to "numeric", "month" to "numeric", "day" to "numeric")
            val time = mapOf("hour" to "numeric", "minute" to "2-digit", "second" to "2-digit")
            when (kind) {
                "time" -> time
                "both" -> date + time
                else -> date
            }
        }
        val hour12 = (o["hour12"] as? JsonPrimitive)?.booleanOrNull
            ?: s("hourCycle")?.let { it == "h11" || it == "h12" }
            ?: shortPattern(locale, date = false).contains('a')
        val english = locale.language == "en"

        val weekday = when (opts["weekday"]) {
            "long" -> "EEEE"
            "narrow" -> "EEEEE"
            null -> null
            else -> "EEE"
        }
        val datePart = datePattern(opts, locale, english)
        val timePart = timePattern(opts, hour12)

        val sb = StringBuilder()
        if (weekday != null) sb.append(weekday)
        if (datePart != null) {
            if (sb.isNotEmpty()) sb.append(if (english) ", " else " ")
            sb.append(datePart)
        }
        if (timePart != null) {
            if (sb.isNotEmpty()) sb.append(if (datePart != null) ", " else " ")
            sb.append(timePart)
        }
        if (opts["timeZoneName"] != null) sb.append(" z")
        return DateTimeFormatter.ofPattern(sb.toString(), locale).format(t)
    }

    private fun style(v: String) = when (v) {
        "full" -> FormatStyle.FULL
        "long" -> FormatStyle.LONG
        "medium" -> FormatStyle.MEDIUM
        else -> FormatStyle.SHORT
    }

    private fun shortPattern(locale: Locale, date: Boolean): String =
        DateTimeFormatterBuilder.getLocalizedDateTimePattern(
            if (date) FormatStyle.SHORT else null,
            if (date) null else FormatStyle.SHORT,
            IsoChronology.INSTANCE,
            locale,
        )

    private fun datePattern(o: Map<String, String>, locale: Locale, english: Boolean): String? {
        val y = when (o["year"]) { null -> null; "2-digit" -> "yy"; else -> "y" }
        val m = when (o["month"]) { null -> null; "2-digit" -> "MM"; "numeric" -> "M"; "long" -> "MMMM"; "narrow" -> "MMMMM"; else -> "MMM" }
        val d = when (o["day"]) { null -> null; "2-digit" -> "dd"; else -> "d" }
        if (y == null && m == null && d == null) return null
        if (m != null && m.length >= 3) {
            // Text month: "Dec 16, 2026" in English, "16 dic 2026" elsewhere.
            return if (english) {
                listOfNotNull(listOfNotNull(m, d).joinToString(" "), y).joinToString(", ")
            } else {
                listOfNotNull(d, m, y).joinToString(" ")
            }
        }
        // Numeric: field order and separator from the locale's short date pattern.
        val p = shortPattern(locale, date = true)
        val order = listOf('d' to d, 'M' to m, 'y' to y)
            .sortedBy { (c, _) -> p.indexOf(c).let { if (it < 0) Int.MAX_VALUE else it } }
            .mapNotNull { it.second }
        val sep = p.firstOrNull { !it.isLetter() && it != '\'' }?.toString() ?: "/"
        return order.joinToString(sep)
    }

    private fun timePattern(o: Map<String, String>, hour12: Boolean): String? {
        val h = when (o["hour"]) {
            null -> null
            "2-digit" -> if (hour12) "hh" else "HH"
            else -> if (hour12) "h" else "HH"
        }
        val parts = listOfNotNull(h, o["minute"]?.let { "mm" }, o["second"]?.let { "ss" })
        if (parts.isEmpty()) return null
        return parts.joinToString(":") + if (h != null && hour12) " a" else ""
    }
}
