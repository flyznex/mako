package com.rama.mako.managers

import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import android.view.View
import android.widget.TextView
import com.rama.bohio.util.LocaleHelper
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

internal fun millisUntilNextMinute(nowMillis: Long): Long = 60_000L - nowMillis % 60_000L

internal class FormatterCache {
    private var pattern: String? = null
    private var locale: Locale? = null
    private var timeZoneId: String? = null
    private var formatter: SimpleDateFormat? = null

    fun get(pattern: String, locale: Locale): SimpleDateFormat {
        val cached = formatter
        val zoneId = TimeZone.getDefault().id
        if (cached != null && pattern == this.pattern && locale == this.locale && zoneId == timeZoneId) return cached
        return SimpleDateFormat(pattern, locale).also {
            formatter = it
            this.pattern = pattern
            this.locale = locale
            timeZoneId = zoneId
        }
    }
}

class ClockManager(
    private val timeTextView: TextView,
    private val dateTextView: TextView,
    context: android.content.Context
) {
    private val prefs = PrefsManager.getInstance(context)
    private val handler = Handler(Looper.getMainLooper())
    private val calendar = Calendar.getInstance()
    private val timeFormatter = FormatterCache()
    private val dateFormatter = FormatterCache()

    private val runnable = object : Runnable {
        override fun run() {
            val clockFormatPref = prefs.getClockFormat()

            val now = System.currentTimeMillis()
            calendar.timeInMillis = now
            val locale = LocaleHelper.getCurrentLocale(dateTextView.resources.configuration)

            // --- Clock ---
            if (clockFormatPref != PrefsManager.ClockFormat.NONE) {
                timeTextView.visibility = View.VISIBLE

                val use24h = when (clockFormatPref) {
                    PrefsManager.ClockFormat.HOUR_24 -> true
                    PrefsManager.ClockFormat.HOUR_12 -> false
                    else -> DateFormat.is24HourFormat(timeTextView.context)
                }

                val pattern = if (use24h) "HH:mm" else "hh:mm a"
                timeTextView.text = timeFormatter.get(pattern, locale).format(calendar.time)
            } else {
                timeTextView.visibility = View.GONE
            }

            // --- Date ---
            val dateFormatPref = prefs.getDateFormat()

            if (prefs.isDateVisible()) {
                dateTextView.visibility = View.VISIBLE

                val datePattern = when (dateFormatPref) {
                    PrefsManager.DateFormat.YMD -> "yyyy-MM-dd"
                    PrefsManager.DateFormat.MDY -> "MM-dd-yyyy"
                    PrefsManager.DateFormat.DMY -> "dd-MM-yyyy"
                    else -> null
                }

                val formattedDate = if (datePattern != null) {
                    dateFormatter.get(datePattern, locale).format(calendar.time)
                } else {
                    DateFormat.getDateFormat(dateTextView.context).format(calendar.time)
                }

                val weekday = calendar.getDisplayName(
                    Calendar.DAY_OF_WEEK,
                    Calendar.LONG,
                    locale
                ).orEmpty()

                val dayOfYear = calendar.get(Calendar.DAY_OF_YEAR)
                val weekNumber =
                    if (prefs.isYearWeekVisible()) "w-${calendar.get(Calendar.WEEK_OF_YEAR)}" else null
                val totalDays = calendar.getActualMaximum(Calendar.DAY_OF_YEAR)
                val yearDay = if (prefs.isYearDayVisible()) "$dayOfYear/$totalDays" else null

                val parts = listOfNotNull(weekday, formattedDate, weekNumber, yearDay)
                dateTextView.text = parts.joinToString(" :: ").uppercase(locale)
            } else {
                dateTextView.visibility = View.GONE
            }

            // ponytail: nothing shows seconds, so tick once per minute; a manual clock change is picked up on the next resume
            handler.postDelayed(this, millisUntilNextMinute(now))
        }
    }

    fun start() {
        handler.removeCallbacks(runnable)
        handler.post(runnable)
    }

    fun stop() = handler.removeCallbacks(runnable)
}
