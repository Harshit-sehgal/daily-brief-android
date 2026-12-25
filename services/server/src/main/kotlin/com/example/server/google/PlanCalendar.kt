package com.example.server.google

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** One block of planned work as it appears in the reader's Google Calendar. */
data class PlannedEvent(val id: String, val title: String, val startMs: Long, val endMs: Long)

/** An event found in the plan calendar. No time means one this app did not write in that shape. */
data class WrittenEvent(val id: String, val title: String? = null, val startMs: Long? = null, val endMs: Long? = null)

/**
 * What must change in the plan calendar so it shows exactly the plan. Pure, so the rule
 * is pinned by test: an event's id is derived from the block, its times and its title,
 * which makes a moved or renamed block a different event (the old one is deleted, the
 * new one inserted) and makes writing the same plan twice a no-op.
 */
object PlanCalendarDiff {
  data class Changes(val insert: List<PlannedEvent>, val delete: List<String>)

  /** Google accepts client-chosen ids of base32hex characters; lowercase hex is a subset. */
  fun eventId(blockId: String, startMs: Long, endMs: Long, title: String): String =
    "db" + MessageDigest.getInstance("SHA-1").digest("$blockId|$startMs|$endMs|$title".toByteArray())
      .joinToString("") { "%02x".format(it) }

  private val OWN_ID = Regex("db[0-9a-f]{40}")

  /**
   * Lets a wanted event keep the one already in the calendar that says the same thing.
   * Planning again gives every block a new identity, also the ones that did not move, and
   * by id alone each of those was deleted and written once more: two calls to Google a
   * block, and a calendar that emptied and filled up again in front of the reader.
   */
  fun adopt(desired: List<PlannedEvent>, existing: List<WrittenEvent>): List<PlannedEvent> {
    val wantedIds = desired.mapTo(HashSet()) { it.id }
    val existingIds = existing.mapTo(HashSet()) { it.id }
    val spare =
      existing
        .filter { it.id !in wantedIds && OWN_ID.matches(it.id) }
        .groupByTo(HashMap(), { Triple(it.title, it.startMs?.seconds(), it.endMs?.seconds()) }, { it.id })
    return desired.map { event ->
      val same =
        if (event.id in existingIds) null
        else spare[Triple(event.title, event.startMs.seconds(), event.endMs.seconds())]?.removeLastOrNull()
      if (same == null) event else event.copy(id = same)
    }
  }

  /** Google keeps no more than whole seconds. */
  private fun Long.seconds(): Long = Math.floorDiv(this, 1_000L)

  fun changes(desired: List<PlannedEvent>, existingIds: Set<String>): Changes {
    val wanted = desired.associateBy { it.id }
    return Changes(
      insert = wanted.values.filter { it.id !in existingIds },
      delete = existingIds.filter { it !in wanted },
    )
  }
}

internal class PlanCalendarFailure(val statusCode: Int, message: String) : IllegalStateException(message)

/** The calendar the plan is written to. */
interface PlanCalendar {
  fun create(timeZone: String): String

  /** The events in the window, or null when the calendar no longer exists. */
  fun events(calendarId: String, fromMs: Long, toMs: Long): List<WrittenEvent>?

  fun insert(calendarId: String, event: PlannedEvent)

  fun delete(calendarId: String, eventId: String)
}

/**
 * Google Calendar under `calendar.app.created`: the notebook may create secondary
 * calendars and manage events on those alone. It cannot read or change any calendar
 * the reader made themselves.
 */
class GooglePlanCalendar(
  private val accessToken: String,
  private val baseUrl: String = "https://www.googleapis.com",
  private val pause: (Long) -> Unit = Thread::sleep,
) : PlanCalendar {
  private val client = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
  private val json = Json { ignoreUnknownKeys = true }
  private var waitedMs = 0L

  @Serializable
  private data class Id(val id: String)

  @Serializable
  private data class Moment(val dateTime: String? = null) {
    fun ms(): Long? = dateTime?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() }
  }

  @Serializable
  private data class Item(
    val id: String,
    val summary: String? = null,
    val start: Moment? = null,
    val end: Moment? = null,
    val recurrence: List<String> = emptyList(),
  ) {
    /** One the reader made repeat says more than the plan does, so it is not the same event. */
    fun written() = if (recurrence.isEmpty()) WrittenEvent(id, summary, start?.ms(), end?.ms()) else WrittenEvent(id)
  }

  @Serializable
  private data class EventPage(val items: List<Item> = emptyList(), val nextPageToken: String? = null)

  override fun create(timeZone: String): String {
    val body = buildJsonObject {
      put("summary", CALENDAR_NAME)
      put("description", "Your planned work, written here by Daily Brief. Changes made here are not read back.")
      put("timeZone", timeZone)
    }
    // Not after a server error: the calendar may have been made, and a second one would show.
    val (code, text) = send("POST", "$baseUrl/calendar/v3/calendars", body.toString(), againAfterServerError = false)
    if (code !in 200..299) throw PlanCalendarFailure(code, "creating the plan calendar failed: $code")
    return json.decodeFromString<Id>(text).id
  }

  override fun events(calendarId: String, fromMs: Long, toMs: Long): List<WrittenEvent>? {
    val events = mutableListOf<WrittenEvent>()
    var pageToken: String? = null
    do {
      val url =
        "$baseUrl/calendar/v3/calendars/${calendarId.enc()}/events?timeMin=${iso(fromMs)}&timeMax=${iso(toMs)}" +
          "&showDeleted=false&maxResults=250&fields=items(id,summary,start,end,recurrence),nextPageToken" + (pageToken?.let { "&pageToken=${it.enc()}" } ?: "")
      val (code, text) = send("GET", url, null)
      if (code == 404 || code == 410) return null
      if (code !in 200..299) throw PlanCalendarFailure(code, "reading the plan calendar failed: $code")
      val page = json.decodeFromString<EventPage>(text)
      events += page.items.map { it.written() }
      pageToken = page.nextPageToken?.takeIf { it.isNotBlank() }
    } while (pageToken != null)
    return events
  }

  override fun insert(calendarId: String, event: PlannedEvent) {
    val body = buildJsonObject {
      put("id", event.id)
      put("summary", event.title)
      put("status", "confirmed")
      putJsonObject("start") { put("dateTime", iso(event.startMs)) }
      putJsonObject("end") { put("dateTime", iso(event.endMs)) }
      putJsonObject("reminders") { put("useDefault", false) }
    }.toString()
    val events = "$baseUrl/calendar/v3/calendars/${calendarId.enc()}/events"
    val (code, _) = send("POST", events, body)
    if (code in 200..299) return
    // Google keeps a deleted event's id. A block moved away and back to the same time
    // has the same id again, so the insert is refused; writing over it brings it back.
    if (code == 409) {
      val (restored, _) = send("PUT", "$events/${event.id}", body)
      if (restored in 200..299) return
      throw PlanCalendarFailure(restored, "restoring a plan event failed: $restored")
    }
    throw PlanCalendarFailure(code, "writing a plan event failed: $code")
  }

  override fun delete(calendarId: String, eventId: String) {
    val (code, _) = send("DELETE", "$baseUrl/calendar/v3/calendars/${calendarId.enc()}/events/$eventId", null)
    // Already gone is what was wanted.
    if (code !in 200..299 && code != 404 && code != 410) throw PlanCalendarFailure(code, "removing a plan event failed: $code")
  }

  /**
   * One call, made again when Google asks for patience, waiting twice as long each time as
   * its guide says to. Giving up at the first such answer left the old plan taken down and
   * the new one half written. Every call here is safe to repeat: an insert that did arrive
   * answers 409 and is written over, a delete that did answers 410.
   */
  private fun send(method: String, url: String, body: String?, againAfterServerError: Boolean = true): Pair<Int, String> {
    var wait = 1_000L
    while (true) {
      val answer = sendOnce(method, url, body)
      val again = askedToSlowDown(answer) || (againAfterServerError && answer.first in SERVER_TROUBLE)
      if (!again || waitedMs >= PATIENCE_MS) return answer
      val ms = wait + Random.nextLong(1_000)
      pause(ms)
      waitedMs += ms
      wait *= 2
    }
  }

  /** 403 is also how Google says "not allowed", which waiting does not change. */
  private fun askedToSlowDown(answer: Pair<Int, String>): Boolean =
    answer.first == 429 || (answer.first == 403 && RATE_LIMIT.containsMatchIn(answer.second))

  private fun sendOnce(method: String, url: String, body: String?): Pair<Int, String> {
    val request =
      Request.Builder()
        .url(url)
        .header("Authorization", "Bearer $accessToken")
        .method(method, body?.toRequestBody("application/json; charset=utf-8".toMediaType()))
        .build()
    client.newCall(request).execute().use { response -> return response.code to response.body?.string().orEmpty() }
  }

  private fun iso(ms: Long): String = Instant.ofEpochMilli(ms).toString()

  private fun String.enc(): String = java.net.URLEncoder.encode(this, Charsets.UTF_8).replace("+", "%20")

  companion object {
    const val CALENDAR_NAME = "Daily Brief"

    /** For the whole push, not for each call: Google counts by the minute. */
    private const val PATIENCE_MS = 60_000L
    private val SERVER_TROUBLE = setOf(500, 502, 503, 504)
    private val RATE_LIMIT = Regex("\"(userRateLimitExceeded|rateLimitExceeded)\"")
  }
}

/** Fixture mode's plan calendar: an in-memory set per workspace, readable by the journey. */
object FixturePlanCalendar {
  val events = ConcurrentHashMap<String, MutableMap<String, PlannedEvent>>()
  val pushedAt = ConcurrentHashMap<String, Long>()

  fun of(workspaceId: String): PlanCalendar =
    object : PlanCalendar {
      private val held get() = events.getOrPut(workspaceId) { ConcurrentHashMap() }

      override fun create(timeZone: String): String = "fixture-plan-calendar"

      override fun events(calendarId: String, fromMs: Long, toMs: Long): List<WrittenEvent> =
        held.values.map { WrittenEvent(it.id, it.title, it.startMs, it.endMs) }

      override fun insert(calendarId: String, event: PlannedEvent) {
        held[event.id] = event
      }

      override fun delete(calendarId: String, eventId: String) {
        held.remove(eventId)
      }
    }
}

/** Writes the plan to a calendar: creates it when missing, then makes it match. Returns the calendar's id. */
object PlanCalendarSync {
  fun run(
    calendar: PlanCalendar,
    calendarId: String?,
    timeZone: String,
    desired: List<PlannedEvent>,
    fromMs: Long,
    toMs: Long,
    created: (String) -> Unit = {},
  ): String {
    fun make() = calendar.create(timeZone).also(created)
    var id = calendarId ?: make()
    // The reader deleted the calendar: make it again rather than fail for ever.
    val existing = calendar.events(id, fromMs, toMs) ?: run {
      id = make()
      emptyList()
    }
    val changes = PlanCalendarDiff.changes(PlanCalendarDiff.adopt(desired, existing), existing.mapTo(HashSet()) { it.id })
    changes.delete.forEach { calendar.delete(id, it) }
    changes.insert.forEach { calendar.insert(id, it) }
    return id
  }
}
