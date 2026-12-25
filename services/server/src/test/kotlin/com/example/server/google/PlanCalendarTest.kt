package com.example.server.google

import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress

/**
 * The plan calendar, proven against a local HTTP server standing in for Google: no
 * credentials, the client's `baseUrl` points at the test's own server. What Google
 * itself accepts is the runbook's real-account leg.
 */
class PlanCalendarTest {
  private lateinit var server: HttpServer
  private lateinit var baseUrl: String
  private val calls = mutableListOf<String>() // "METHOD path", in order
  private val bodies = mutableListOf<String>()
  private lateinit var responder: (String) -> Pair<Int, String>

  @Before
  fun bootServer() {
    calls.clear()
    bodies.clear()
    responder = { 200 to "{}" }
    server = HttpServer.create(InetSocketAddress(0), 0)
    server.createContext("/calendar/") { exchange ->
      val call = "${exchange.requestMethod} ${exchange.requestURI}"
      calls.add(call)
      bodies.add(exchange.requestBody.readBytes().decodeToString())
      val (code, body) = responder(call)
      val bytes = body.toByteArray()
      // 204 and friends carry no body; -1 tells the JDK server so.
      exchange.sendResponseHeaders(code, if (bytes.isEmpty()) -1 else bytes.size.toLong())
      if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) } else exchange.close()
    }
    server.start()
    baseUrl = "http://localhost:${server.address.port}"
  }

  @After
  fun stopServer() {
    server.stop(0)
  }

  private val hour = 3_600_000L
  private fun event(block: String, startHour: Long, title: String = "Write the proposal") =
    PlannedEvent(PlanCalendarDiff.eventId(block, startHour * hour, (startHour + 1) * hour, title), title, startHour * hour, (startHour + 1) * hour)

  @Test
  fun `an event id is stable for a block and changes when it moves or is renamed`() {
    val id = PlanCalendarDiff.eventId("b1", 1, 2, "Write")
    assertEquals(id, PlanCalendarDiff.eventId("b1", 1, 2, "Write"))
    assertNotEquals(id, PlanCalendarDiff.eventId("b1", 1, 3, "Write"))
    assertNotEquals(id, PlanCalendarDiff.eventId("b1", 1, 2, "Rewrite"))
    // Google's rule for client-chosen ids: base32hex characters, 5 to 1024 of them.
    assertTrue(Regex("[a-v0-9]{5,1024}").matches(id))
  }

  @Test
  fun `only what differs is written, and writing the same plan twice writes nothing`() {
    val kept = event("b1", 9)
    val added = event("b2", 11)
    val changes = PlanCalendarDiff.changes(listOf(kept, added), setOf(kept.id, "db-stale"))

    assertEquals(listOf(added), changes.insert)
    assertEquals(listOf("db-stale"), changes.delete)
    assertEquals(PlanCalendarDiff.Changes(emptyList(), emptyList()), PlanCalendarDiff.changes(listOf(kept, added), setOf(kept.id, added.id)))
  }

  @Test
  fun `a first write creates the calendar, then inserts the plan`() {
    responder = { call ->
      when {
        call == "POST /calendar/v3/calendars" -> 200 to """{"id":"cal-1"}"""
        call.startsWith("GET ") -> 200 to """{"items":[]}"""
        else -> 200 to "{}"
      }
    }
    val planned = event("b1", 9)

    val id = PlanCalendarSync.run(GooglePlanCalendar("token", baseUrl), null, "Asia/Kolkata", listOf(planned), 0, 100 * hour)

    assertEquals("cal-1", id)
    assertEquals("POST /calendar/v3/calendars", calls[0])
    assertTrue(bodies[0].contains("\"timeZone\":\"Asia/Kolkata\""))
    assertTrue(calls[1].startsWith("GET /calendar/v3/calendars/cal-1/events?timeMin=1970-01-01T00:00:00Z"))
    assertEquals("POST /calendar/v3/calendars/cal-1/events", calls[2])
    assertTrue(bodies[2].contains("\"id\":\"${planned.id}\""))
    assertTrue(bodies[2].contains("\"dateTime\":\"1970-01-01T09:00:00Z\""))
  }

  @Test
  fun `events are read across pages and stale ones are removed, gone already counting as removed`() {
    val kept = event("b1", 9)
    responder = { call ->
      when {
        call.startsWith("GET ") && call.contains("pageToken=p2") -> 200 to """{"items":[{"id":"db-old"}]}"""
        call.startsWith("GET ") -> 200 to """{"items":[{"id":"${kept.id}"}],"nextPageToken":"p2"}"""
        call.startsWith("DELETE ") -> 410 to ""
        else -> 200 to "{}"
      }
    }

    PlanCalendarSync.run(GooglePlanCalendar("token", baseUrl), "cal-1", "UTC", listOf(kept), 0, 100 * hour)

    assertEquals(listOf("GET", "GET", "DELETE"), calls.map { it.substringBefore(' ') })
    assertEquals("DELETE /calendar/v3/calendars/cal-1/events/db-old", calls[2])
  }

  @Test
  fun `an id Google still remembers as deleted is written over instead of refused`() {
    val back = event("b1", 9)
    responder = { call ->
      when {
        call.startsWith("GET ") -> 200 to """{"items":[]}"""
        call.startsWith("POST ") -> 409 to """{"error":"duplicate"}"""
        else -> 200 to "{}"
      }
    }

    PlanCalendarSync.run(GooglePlanCalendar("token", baseUrl), "cal-1", "UTC", listOf(back), 0, 100 * hour)

    assertEquals("PUT /calendar/v3/calendars/cal-1/events/${back.id}", calls.last())
    assertTrue(bodies.last().contains("\"status\":\"confirmed\""))
  }

  @Test
  fun `a calendar the reader deleted is made again`() {
    responder = { call ->
      when {
        call.startsWith("GET /calendar/v3/calendars/gone/") -> 404 to "{}"
        call == "POST /calendar/v3/calendars" -> 200 to """{"id":"cal-2"}"""
        else -> 200 to "{}"
      }
    }

    val id = PlanCalendarSync.run(GooglePlanCalendar("token", baseUrl), "gone", "UTC", listOf(event("b1", 9)), 0, 100 * hour)

    assertEquals("cal-2", id)
    assertEquals("POST /calendar/v3/calendars/cal-2/events", calls.last())
    assertNull(GooglePlanCalendar("token", baseUrl).events("gone", 0, hour))
  }

  @Test
  fun `a refused token surfaces as 401 so the caller can refresh once`() {
    responder = { 401 to """{"error":"invalid_token"}""" }

    val failure =
      assertThrows(PlanCalendarFailure::class.java) {
        PlanCalendarSync.run(GooglePlanCalendar("stale", baseUrl), "cal-1", "UTC", emptyList(), 0, hour)
      }

    assertEquals(401, failure.statusCode)
  }

  /** A Google that remembers: what is in the calendar, and which ids it has ever seen. */
  private inner class Calendar {
    val live = linkedMapOf<String, String>()
    private val seen = mutableSetOf<String>()
    var refuseNext = 0
    var refusal = 403 to """{"error":{"errors":[{"domain":"usageLimits","reason":"rateLimitExceeded"}],"code":403}}"""
    var writeBeforeRefusing = false

    init {
      responder = { call ->
        val id = call.substringAfterLast('/')
        val body = bodies.last()
        val answer: () -> Pair<Int, String> = {
          when (call.substringBefore(' ')) {
            "GET" -> 200 to """{"items":[${live.values.joinToString(",")}]}"""
            "POST" -> {
              val new = Regex("\"id\":\"(\\w+)\"").find(body)!!.groupValues[1]
              if (seen.add(new)) { live[new] = body; 200 to "{}" } else 409 to "{}"
            }
            "PUT" -> { live[id] = body; 200 to "{}" }
            else -> if (live.remove(id) != null) 204 to "" else 410 to ""
          }
        }
        if (refuseNext > 0 && !call.startsWith("GET ")) {
          refuseNext--
          if (writeBeforeRefusing) answer()
          refusal
        } else {
          answer()
        }
      }
    }

    val waited = mutableListOf<Long>()

    fun push(vararg plan: PlannedEvent): Map<String, Int> {
      calls.clear()
      bodies.clear()
      PlanCalendarSync.run(GooglePlanCalendar("token", baseUrl) { waited += it }, "cal-1", "UTC", plan.toList(), 0, 100 * hour)
      return calls.groupingBy { it.substringBefore(' ') }.eachCount()
    }

    fun times() = live.values.map { Regex("T(\\d\\d):").find(it)!!.groupValues[1].toInt() }.sorted()
  }

  @Test
  fun `planning again writes only the blocks that moved, though every block is a new one`() {
    val google = Calendar()
    google.push(event("a1", 9), event("a2", 10), event("a3", 11))

    assertEquals(mapOf("GET" to 1), google.push(event("b1", 9), event("b2", 10), event("b3", 11)))
    // And again from there: a kept event no longer carries the id its block would give it.
    assertEquals(mapOf("GET" to 1), google.push(event("c1", 9), event("c2", 10), event("c3", 11)))
    assertEquals(mapOf("GET" to 1, "DELETE" to 1, "POST" to 1), google.push(event("d1", 9), event("d2", 10), event("d3", 14)))
    assertEquals(listOf(9, 10, 14), google.times())
    // Undo brings the first blocks back, one of them under an id Google has seen before.
    google.push(event("a1", 9), event("a2", 10), event("a3", 11))
    assertEquals(listOf(9, 10, 11), google.times())
  }

  @Test
  fun `two blocks that say the same thing keep two events, and one that goes takes one with it`() {
    val google = Calendar()
    google.push(event("a1", 9), event("a2", 9))
    assertEquals(mapOf("GET" to 1), google.push(event("b1", 9), event("b2", 9)))
    assertEquals(mapOf("GET" to 1, "DELETE" to 1), google.push(event("c1", 9)))
    assertEquals(mapOf("GET" to 1, "POST" to 1), google.push(event("d1", 9), event("d2", 9)))
    assertEquals(listOf(9, 9), google.times())
  }

  @Test
  fun `only an event of ours that says exactly the same is kept`() {
    val wanted = event("new", 9)
    val old = event("old", 9).id
    fun kept(item: String): Boolean {
      responder = { call -> if (call.startsWith("GET ")) 200 to """{"items":[$item]}""" else 200 to "{}" }
      calls.clear()
      PlanCalendarSync.run(GooglePlanCalendar("token", baseUrl), "cal-1", "UTC", listOf(wanted), 0, 100 * hour)
      return calls.size == 1
    }
    fun item(id: String = old, title: String = wanted.title, start: String = "1970-01-01T09:00:00Z", more: String = "") =
      """{"id":"$id","summary":"$title","start":{"dateTime":"$start"},"end":{"dateTime":"1970-01-01T10:00:00Z"}$more}"""

    assertTrue(kept(item()))
    assertTrue("Google answers in the calendar's own zone", kept(item(start = "1970-01-01T14:30:00+05:30")))
    assertEquals(false, kept(item(title = "Renamed by the reader")))
    assertEquals(false, kept(item(start = "1970-01-01T08:00:00Z")))
    assertEquals(false, kept(item(id = "written0by0the0reader")))
    assertEquals(false, kept(item(more = ""","recurrence":["RRULE:FREQ=DAILY"]""")))
    assertEquals(false, kept("""{"id":"$old","summary":"${wanted.title}","start":{"date":"1970-01-01"},"end":{"date":"1970-01-02"}}"""))
  }

  @Test
  fun `asked to slow down, it waits longer each time and finishes the plan`() {
    val google = Calendar()
    google.push(event("a1", 9), event("a2", 10))
    google.refuseNext = 3
    google.push(event("b1", 12), event("b2", 13))

    assertEquals(listOf(12, 13), google.times())
    assertEquals(3, google.waited.size)
    google.waited.forEachIndexed { i, ms -> assertTrue("wait $i was $ms", ms in (1_000L shl i) until (1_000L shl i) + 1_000) }
  }

  @Test
  fun `held back again and again, it still gets through a long plan`() {
    val google = Calendar()
    val inner = responder
    var n = 0
    responder = { call -> if (++n % 5 == 0) google.refusal else inner(call) }
    google.push(*(0 until 90).map { event("b$it", (it % 24).toLong()) }.toTypedArray())

    assertEquals(90, google.live.size)
    assertTrue("each wait starts small again", google.waited.all { it < 2_000 })
  }

  @Test
  fun `a call that was carried out and still answered with an error is not carried out twice`() {
    val google = Calendar()
    google.push(event("a1", 9))
    google.refusal = 503 to ""
    google.writeBeforeRefusing = true
    google.refuseNext = 1
    google.push(event("b1", 12)) // the delete
    google.push(event("b1", 12), event("b2", 13).also { google.refuseNext = 1 }) // the insert

    assertEquals(listOf(12, 13), google.times())
  }

  @Test
  fun `it stops asking after a minute, and at once when it is simply not allowed`() {
    val google = Calendar()
    google.refuseNext = Int.MAX_VALUE
    assertThrows(PlanCalendarFailure::class.java) { google.push(event("a1", 9)) }
    assertTrue(google.waited.sum() in 60_000L..70_000L)

    google.waited.clear()
    google.refusal = 403 to """{"error":{"errors":[{"reason":"forbidden"}],"code":403}}"""
    assertThrows(PlanCalendarFailure::class.java) { google.push(event("a1", 9)) }
    assertEquals(emptyList<Long>(), google.waited)
  }

  @Test
  fun `a calendar just made is known before anything is written to it`() {
    val known = mutableListOf<String>()
    responder = { call ->
      when {
        call == "POST /calendar/v3/calendars" -> 200 to """{"id":"cal-1"}"""
        call.startsWith("GET ") -> 200 to """{"items":[]}"""
        else -> 400 to ""
      }
    }
    assertThrows(PlanCalendarFailure::class.java) {
      PlanCalendarSync.run(GooglePlanCalendar("token", baseUrl), null, "UTC", listOf(event("b1", 9)), 0, 100 * hour, known::add)
    }
    assertEquals(listOf("cal-1"), known)
  }
}
