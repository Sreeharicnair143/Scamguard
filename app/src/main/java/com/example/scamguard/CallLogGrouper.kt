package com.example.scamguard

import android.content.Context
import android.provider.CallLog
import android.text.format.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs

enum class CallDirection {
    INCOMING, OUTGOING, MISSED, DECLINED, BLOCKED, UNKNOWN;

    fun label(): String = when (this) {
        INCOMING -> "Incoming"
        OUTGOING -> "Outgoing"
        MISSED -> "Missed"
        DECLINED -> "Declined"
        BLOCKED -> "Blocked"
        UNKNOWN -> "Call"
    }

    fun isNegative(): Boolean = this == MISSED || this == DECLINED || this == BLOCKED

    companion object {
        fun fromCallLogType(type: Int): CallDirection = when (type) {
            CallLog.Calls.INCOMING_TYPE -> INCOMING
            CallLog.Calls.OUTGOING_TYPE -> OUTGOING
            CallLog.Calls.MISSED_TYPE -> MISSED
            CallLog.Calls.REJECTED_TYPE -> DECLINED
            CallLog.Calls.BLOCKED_TYPE -> BLOCKED
            else -> UNKNOWN
        }
    }
}

data class CallEntry(
    val id: Long,
    val number: String,
    val normalizedNumber: String,
    val cachedName: String?,
    val contactName: String?,
    val photoUri: String?,
    val callType: Int,
    val direction: CallDirection,
    val timestampMs: Long,
    val durationSec: Long,
    val isRead: Boolean,
    val reputation: CallerReputation,
    val isFavorite: Boolean,
    val isKnownContact: Boolean,
    val matchedRecording: CallRecordingItem? = null
) {
    val hasRecording: Boolean get() = matchedRecording != null
}

data class GroupedCallLogItem(
    val groupKey: String,
    val primaryNumber: String,
    val normalizedNumber: String,
    val displayName: String,
    val photoUri: String?,
    val latestDirection: CallDirection,
    val latestTimestampMs: Long,
    val latestDurationSec: Long,
    val totalDurationSec: Long,
    val callCount: Int,
    val entries: List<CallEntry>,
    val isUnreadMissed: Boolean,
    val isKnownContact: Boolean,
    val isFavorite: Boolean,
    val isScamAlert: Boolean,
    val isBlocked: Boolean,
    val reputation: CallerReputation,
    val hasRecording: Boolean,
    val sectionLabel: String
)

sealed class RecentsListItem {
    data class Header(val title: String, val count: Int) : RecentsListItem()
    data class CallGroup(val group: GroupedCallLogItem) : RecentsListItem()
    data class RecordingEntry(val recording: CallRecordingItem) : RecentsListItem()
}

data class ContactRowModel(
    val name: String,
    val number: String,
    val normalizedNumber: String,
    val photoUri: String?,
    val isFavorite: Boolean,
    val sectionLetter: String
)

sealed class ContactsListItem {
    data class Header(val title: String) : ContactsListItem()
    data class Contact(val model: ContactRowModel) : ContactsListItem()
}

data class T9ContactMatch(
    val name: String,
    val number: String,
    val normalizedNumber: String,
    val photoUri: String?,
    val matchedByName: Boolean
)

/**
 * Pure mapper that groups consecutive same-day call log entries by normalized phone number,
 * injects calendar date section headers (`Today`, `Yesterday`, `Earlier this week`, `Older`),
 * matches saved recordings, and provides human-readable timestamp & T9 formatting helpers.
 */
object CallLogGrouper {

    private const val DAY_MS = 24L * 60L * 60L * 1000L
    private const val RECORDING_MATCH_WINDOW_MS = 5L * 60L * 1000L

    fun groupIntoSections(
        entriesSortedDesc: List<CallEntry>,
        nowMs: Long = System.currentTimeMillis()
    ): List<RecentsListItem> {
        if (entriesSortedDesc.isEmpty()) return emptyList()

        val groups = mutableListOf<GroupedCallLogItem>()
        val bucket = mutableListOf<CallEntry>()
        var currentDayKey = ""
        var currentCallerKey = ""
        var currentSection = ""

        fun flushBucket() {
            if (bucket.isEmpty()) return
            val first = bucket.first()
            val bestName = bucket.firstNotNullOfOrNull { it.contactName?.takeIf(String::isNotBlank) }
                ?: bucket.firstNotNullOfOrNull { it.cachedName?.takeIf(String::isNotBlank) }
                ?: first.reputation.identifiedName.takeIf { it != "Unknown" && it.isNotBlank() }
                ?: formatPhoneDisplay(first.number)
            val bestPhoto = bucket.firstNotNullOfOrNull { it.photoUri?.takeIf(String::isNotBlank) }
            val knownContact = bucket.any { it.isKnownContact }
            val isFav = bucket.any { it.isFavorite }
            val isBlocked = first.reputation.isBlocked || bucket.any { it.direction == CallDirection.BLOCKED }
            val isScam = !knownContact && (first.reputation.reportCount > 0 || isBlocked)
            val hasRec = bucket.any { it.hasRecording }
            val unreadMissed = first.direction == CallDirection.MISSED && !first.isRead
            val totalDuration = bucket.sumOf { it.durationSec }

            val groupKey = "${currentDayKey}_${currentCallerKey}_${first.id}_${bucket.size}"
            groups.add(
                GroupedCallLogItem(
                    groupKey = groupKey,
                    primaryNumber = first.number,
                    normalizedNumber = first.normalizedNumber,
                    displayName = bestName,
                    photoUri = bestPhoto,
                    latestDirection = first.direction,
                    latestTimestampMs = first.timestampMs,
                    latestDurationSec = first.durationSec,
                    totalDurationSec = totalDuration,
                    callCount = bucket.size,
                    entries = bucket.toList(),
                    isUnreadMissed = unreadMissed,
                    isKnownContact = knownContact,
                    isFavorite = isFav,
                    isScamAlert = isScam,
                    isBlocked = isBlocked,
                    reputation = first.reputation,
                    hasRecording = hasRec,
                    sectionLabel = currentSection
                )
            )
            bucket.clear()
        }

        val calToday = startOfDayCalendar(nowMs)
        val todayStartMs = calToday.timeInMillis
        val yesterdayStartMs = (calToday.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }.timeInMillis
        val weekStartMs = (calToday.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -6) }.timeInMillis

        for (entry in entriesSortedDesc) {
            val dayKey = localDayKey(entry.timestampMs)
            val callerKey = entry.normalizedNumber.ifBlank { entry.number.trim().lowercase(Locale.ROOT) }
            val section = resolveSection(entry.timestampMs, todayStartMs, yesterdayStartMs, weekStartMs)

            if (bucket.isNotEmpty() && (dayKey != currentDayKey || callerKey != currentCallerKey)) {
                flushBucket()
            }

            if (bucket.isEmpty()) {
                currentDayKey = dayKey
                currentCallerKey = callerKey
                currentSection = section
            }
            bucket.add(entry)
        }
        flushBucket()

        val result = mutableListOf<RecentsListItem>()
        val groupedBySection = groups.groupBy { it.sectionLabel }
        val orderedSections = listOf("Today", "Yesterday", "Earlier this week", "Older")
        for (sec in orderedSections) {
            val items = groupedBySection[sec].orEmpty()
            if (items.isNotEmpty()) {
                result.add(RecentsListItem.Header(sec, items.size))
                items.forEach { result.add(RecentsListItem.CallGroup(it)) }
            }
        }
        return result
    }

    fun groupContactsAlphabetically(contacts: List<ContactRowModel>): List<ContactsListItem> {
        if (contacts.isEmpty()) return emptyList()
        val result = mutableListOf<ContactsListItem>()
        val favorites = contacts.filter { it.isFavorite }
        val regular = contacts.filterNot { it.isFavorite }

        if (favorites.isNotEmpty()) {
            result.add(ContactsListItem.Header("Favorites"))
            favorites.forEach { result.add(ContactsListItem.Contact(it)) }
        }

        var lastSection: String? = null
        for (contact in regular) {
            if (contact.sectionLetter != lastSection) {
                lastSection = contact.sectionLetter
                result.add(ContactsListItem.Header(contact.sectionLetter))
            }
            result.add(ContactsListItem.Contact(contact))
        }
        return result
    }

    fun matchRecordingForCall(
        normalizedNumber: String,
        callTimestampMs: Long,
        callDurationSec: Long,
        recordingsByNorm: Map<String, List<CallRecordingItem>>
    ): CallRecordingItem? {
        if (normalizedNumber.isBlank()) return null
        val candidates = recordingsByNorm[normalizedNumber] ?: return null
        val callEndMs = callTimestampMs + (callDurationSec * 1000L)
        return candidates.minByOrNull { rec ->
            val dStart = abs(rec.timestampMs - callTimestampMs)
            val dEnd = abs(rec.timestampMs - callEndMs)
            minOf(dStart, dEnd)
        }?.takeIf { rec ->
            val dStart = abs(rec.timestampMs - callTimestampMs)
            val dEnd = abs(rec.timestampMs - callEndMs)
            minOf(dStart, dEnd) <= RECORDING_MATCH_WINDOW_MS ||
                (rec.timestampMs in (callTimestampMs - 60_000L)..(callEndMs + 60_000L))
        }
    }

    fun formatTimeForSection(context: Context, timestampMs: Long, sectionLabel: String): String {
        val use24h = DateFormat.is24HourFormat(context)
        val timePattern = if (use24h) "HH:mm" else "h:mm a"
        val timeStr = SimpleDateFormat(timePattern, Locale.getDefault())
            .format(Date(timestampMs))
            .lowercase(Locale.getDefault())
        return when (sectionLabel) {
            "Today", "Yesterday" -> timeStr
            "Earlier this week" -> {
                val day = SimpleDateFormat("EEE", Locale.getDefault()).format(Date(timestampMs))
                "$day, $timeStr"
            }
            else -> {
                val date = SimpleDateFormat("d MMM", Locale.getDefault()).format(Date(timestampMs))
                "$date, $timeStr"
            }
        }
    }

    fun formatFullTimestamp(context: Context, timestampMs: Long): String {
        val use24h = DateFormat.is24HourFormat(context)
        val pattern = if (use24h) "d MMM yyyy, HH:mm" else "d MMM yyyy, h:mm a"
        return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(timestampMs))
    }

    fun formatPhoneDisplay(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "Unknown"
        val digits = trimmed.filter { it.isDigit() }
        return when {
            trimmed.startsWith("+91") && digits.length == 12 -> {
                "+91 ${digits.substring(2, 7)} ${digits.substring(7)}"
            }
            !trimmed.startsWith("+") && digits.length == 10 -> {
                "${digits.substring(0, 5)} ${digits.substring(5)}"
            }
            else -> trimmed
        }
    }

    fun toT9Digits(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text.lowercase(Locale.ROOT)) {
            val mapped = when (ch) {
                'a', 'b', 'c' -> '2'
                'd', 'e', 'f' -> '3'
                'g', 'h', 'i' -> '4'
                'j', 'k', 'l' -> '5'
                'm', 'n', 'o' -> '6'
                'p', 'q', 'r', 's' -> '7'
                't', 'u', 'v' -> '8'
                'w', 'x', 'y', 'z' -> '9'
                in '0'..'9' -> ch
                else -> continue
            }
            sb.append(mapped)
        }
        return sb.toString()
    }

    fun findT9Matches(queryRaw: String, contacts: List<ContactRowModel>, limit: Int = 8): List<T9ContactMatch> {
        val digits = queryRaw.filter { it.isDigit() }
        if (digits.isEmpty() || contacts.isEmpty()) return emptyList()

        val nameMatches = mutableListOf<T9ContactMatch>()
        val numMatches = mutableListOf<T9ContactMatch>()
        val seen = mutableSetOf<String>()

        for (contact in contacts) {
            if (!seen.add(contact.normalizedNumber)) continue
            val t9Name = toT9Digits(contact.name)
            val cleanNum = contact.number.filter { it.isDigit() }
            when {
                cleanNum.contains(digits) -> {
                    numMatches.add(
                        T9ContactMatch(
                            name = contact.name,
                            number = contact.number,
                            normalizedNumber = contact.normalizedNumber,
                            photoUri = contact.photoUri,
                            matchedByName = false
                        )
                    )
                }
                digits.length >= 2 && t9Name.contains(digits) -> {
                    nameMatches.add(
                        T9ContactMatch(
                            name = contact.name,
                            number = contact.number,
                            normalizedNumber = contact.normalizedNumber,
                            photoUri = contact.photoUri,
                            matchedByName = true
                        )
                    )
                }
            }
        }
        return (numMatches + nameMatches).take(limit)
    }

    private fun resolveSection(
        timestampMs: Long,
        todayStartMs: Long,
        yesterdayStartMs: Long,
        weekStartMs: Long
    ): String {
        return when {
            timestampMs >= todayStartMs -> "Today"
            timestampMs >= yesterdayStartMs -> "Yesterday"
            timestampMs >= weekStartMs -> "Earlier this week"
            else -> "Older"
        }
    }

    private fun startOfDayCalendar(timeMs: Long): Calendar {
        return Calendar.getInstance().apply {
            timeInMillis = timeMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
    }

    private fun localDayKey(timeMs: Long): String {
        val c = Calendar.getInstance().apply { timeInMillis = timeMs }
        return "${c.get(Calendar.YEAR)}-${c.get(Calendar.DAY_OF_YEAR)}"
    }

    // Keep reference to avoid unused warning if needed later
    @Suppress("unused")
    private fun daysBetween(aMs: Long, bMs: Long): Long = abs(aMs - bMs) / DAY_MS
}
