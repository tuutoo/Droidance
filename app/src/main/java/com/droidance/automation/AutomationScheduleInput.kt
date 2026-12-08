// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.automation

import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import kotlinx.serialization.json.*

internal class AutomationStartTimeException(val code: String, val repair: String) : IllegalArgumentException(code)

/** Shared protocol for model drafts and the Agent tool; relative offsets use a host-owned clock. */
object AutomationScheduleInput {
    private fun absoluteInput(value: JsonElement?, code: String): String? = when (value) {
        null, JsonNull -> null
        is JsonPrimitive -> value.content
        else -> throw AutomationStartTimeException(code, "Use an ISO-8601 date and time with an explicit UTC offset.")
    }

    private fun parseIsoOffsetMillis(raw: String, code: String): Long {
        val millis = try {
            OffsetDateTime.parse(raw).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
            throw AutomationStartTimeException(code, "Use an ISO-8601 date and time with an explicit UTC offset.")
        } catch (_: ArithmeticException) {
            throw AutomationStartTimeException(code, "Provide a deadline within the supported date range.")
        }
        if (millis <= 0L) {
            throw AutomationStartTimeException(code, "Provide a deadline within the supported date range.")
        }
        return millis
    }

    fun parse(value: JsonObject, referenceTimeMs: Long): AutomationSchedule {
        fun text(key: String) = value[key]?.jsonPrimitive?.contentOrNull
        fun number(key: String, default: Long = 0L): Long = value[key]?.let {
            if (it is JsonNull) default else requireNotNull(it.jsonPrimitive.longOrNull) { "INVALID_$key" }
        } ?: default
        val cadence = AutomationCadence.valueOf(requireNotNull(text("cadence")).uppercase())
        val runAtInput = absoluteInput(value["run_at"], "INVALID_RUN_AT")
        val delayInput = value["delay_minutes"]?.takeUnless { it is JsonNull }
        val usesStartTime = cadence == AutomationCadence.ONCE || cadence == AutomationCadence.INTERVAL
        val startTimeRepair = "Provide exactly one of run_at or delay_minutes."
        if (runAtInput != null && delayInput != null) {
            throw AutomationStartTimeException("CONFLICTING_START_TIME", startTimeRepair)
        }
        if (usesStartTime && runAtInput == null && delayInput == null) {
            throw AutomationStartTimeException("MISSING_START_TIME", startTimeRepair)
        }
        val absolute = runAtInput?.let { parseIsoOffsetMillis(it, "INVALID_RUN_AT") }
        val delay = delayInput?.let {
            it.jsonPrimitive.longOrNull?.takeIf { minutes -> minutes >= 0 }
                ?: throw AutomationStartTimeException("INVALID_DELAY", "Use a nonnegative whole number of minutes.")
        }
        require(usesStartTime || (absolute == null && delay == null)) {
            "START_TIME_REQUIRES_ONCE_OR_INTERVAL"
        }
        require(cadence == AutomationCadence.INTERVAL || number("interval_minutes") == 0L) { "INTERVAL_REQUIRES_INTERVAL_CADENCE" }
        val runAt = try {
            absolute ?: delay?.let { Math.addExact(referenceTimeMs, Math.multiplyExact(it, 60_000L)) } ?: 0L
        } catch (_: ArithmeticException) {
            throw AutomationStartTimeException("INVALID_DELAY", "Provide a delay within the supported date range.")
        }
        val endAt = absoluteInput(value["end_at"], "INVALID_END_AT")
            ?.let { parseIsoOffsetMillis(it, "INVALID_END_AT") } ?: 0L
        return AutomationSchedule(
            cadence = cadence,
            hour = if (cadence in setOf(AutomationCadence.DAILY, AutomationCadence.WEEKLY))
                requireNotNull(value["hour"]?.jsonPrimitive?.intOrNull) else 0,
            minute = if (cadence in setOf(AutomationCadence.DAILY, AutomationCadence.WEEKLY))
                requireNotNull(value["minute"]?.jsonPrimitive?.intOrNull) else 0,
            daysOfWeek = value["days_of_week"]?.takeUnless { it is JsonNull }?.jsonArray
                ?.map { requireNotNull(it.jsonPrimitive.intOrNull) }?.toSet().orEmpty(),
            timeZoneId = requireNotNull(text("time_zone")),
            runAtMs = runAt,
            intervalMinutes = number("interval_minutes"),
            endAtMs = endAt,
            maxOccurrences = number("max_occurrences"),
            missedPolicy = text("missed_policy")?.let { AutomationMissedPolicy.valueOf(it.uppercase()) }
                ?: AutomationMissedPolicy.RUN_ONCE
        )
    }
}
