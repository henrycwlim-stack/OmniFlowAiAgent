package com.omniflow.aiagent.workflow

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import java.util.UUID

@Serializable
enum class ScheduleType { ONCE, WEEKLY }

/** When a saved workflow runs by itself. Time is the phone's local time. */
@Serializable
data class WorkflowSchedule(
    val enabled: Boolean = true,
    val type: ScheduleType = ScheduleType.WEEKLY,
    /** ONCE: the date (LocalDate.toEpochDay). */
    val dateEpochDay: Long? = null,
    val hour: Int = 11,
    val minute: Int = 58,
    /** WEEKLY: the days it runs on. */
    val weekdays: List<DayOfWeek> = emptyList()
)

@Serializable
data class LibraryWorkflow(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val targetPackage: String? = null,
    val targetAppName: String? = null,
    val steps: List<CompiledWorkflowStep>,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val schedule: WorkflowSchedule? = null,
    val lastRunAt: Long? = null,
    val lastResult: String? = null
)

@Serializable
data class WorkflowLibrary(val workflows: List<LibraryWorkflow> = emptyList())

/** Pure schedule maths (no Android): next run time and a readable summary. */
object ScheduleCalc {

    /** Next run strictly after [now], or null (disabled, past one-time date, or no weekdays). */
    fun nextRun(s: WorkflowSchedule, now: ZonedDateTime): ZonedDateTime? {
        if (!s.enabled) return null
        val time = LocalTime.of(s.hour.coerceIn(0, 23), s.minute.coerceIn(0, 59))
        return when (s.type) {
            ScheduleType.ONCE -> {
                val day = s.dateEpochDay?.let { LocalDate.ofEpochDay(it) } ?: return null
                ZonedDateTime.of(day, time, now.zone).takeIf { it.isAfter(now) }
            }
            ScheduleType.WEEKLY -> {
                if (s.weekdays.isEmpty()) return null
                (0L..7L).map { ZonedDateTime.of(now.toLocalDate().plusDays(it), time, now.zone) }
                    .firstOrNull { it.dayOfWeek in s.weekdays && it.isAfter(now) }
            }
        }
    }

    fun describe(s: WorkflowSchedule): String {
        val t = "%02d:%02d".format(s.hour, s.minute)
        val base = when (s.type) {
            ScheduleType.ONCE -> "Once on " + (s.dateEpochDay?.let {
                LocalDate.ofEpochDay(it).format(DateTimeFormatter.ofPattern("EEE, d MMM yyyy", Locale.ENGLISH))
            } ?: "?") + " at $t"
            ScheduleType.WEEKLY -> {
                val days = DayOfWeek.values().filter { it in s.weekdays }
                val label = when {
                    days.size == 7 -> "Every day"
                    days.toSet() == setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY) -> "Weekdays"
                    days.isEmpty() -> "No days chosen"
                    else -> "Every " + days.joinToString(", ") { it.getDisplayName(TextStyle.SHORT, Locale.ENGLISH) }
                }
                "$label at $t"
            }
        }
        return if (s.enabled) base else "$base (off)"
    }

    fun formatRunTime(t: ZonedDateTime): String =
        t.format(DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", Locale.ENGLISH))
}

/** Saved workflows, kept in app-private storage (keywords and settings only; no screenshots). */
object WorkflowLibraryStore {
    private const val FILE_NAME = "library.json"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
    private val lock = Any()

    fun load(context: Context): WorkflowLibrary = synchronized(lock) {
        runCatching {
            val f = File(context.filesDir, FILE_NAME)
            if (!f.exists()) WorkflowLibrary() else json.decodeFromString(WorkflowLibrary.serializer(), f.readText())
        }.getOrDefault(WorkflowLibrary())
    }

    private fun save(context: Context, lib: WorkflowLibrary) = synchronized(lock) {
        val f = File(context.filesDir, FILE_NAME)
        val tmp = File(context.filesDir, "$FILE_NAME.tmp")
        tmp.writeText(json.encodeToString(WorkflowLibrary.serializer(), lib))
        if (!tmp.renameTo(f)) {
            f.writeText(tmp.readText())
            tmp.delete()
        }
    }

    fun get(context: Context, id: String): LibraryWorkflow? = load(context).workflows.firstOrNull { it.id == id }

    /** Inserts or replaces by id. */
    fun upsert(context: Context, wf: LibraryWorkflow) = synchronized(lock) {
        val lib = load(context)
        val list = lib.workflows.filterNot { it.id == wf.id } + wf
        save(context, WorkflowLibrary(list.sortedBy { it.name.lowercase() }))
    }

    fun update(context: Context, id: String, change: (LibraryWorkflow) -> LibraryWorkflow) = synchronized(lock) {
        val lib = load(context)
        save(context, WorkflowLibrary(lib.workflows.map { if (it.id == id) change(it) else it }))
    }

    fun delete(context: Context, id: String) = synchronized(lock) {
        val lib = load(context)
        save(context, WorkflowLibrary(lib.workflows.filterNot { it.id == id }))
    }
}
