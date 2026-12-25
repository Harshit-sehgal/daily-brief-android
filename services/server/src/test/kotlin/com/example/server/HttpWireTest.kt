package com.example.server

import com.example.contract.PlannerApi
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** The real module with a few extra routes: the real large responses need a database. */
class HttpWireTest {
  private val config =
    Config(
      databaseUrl = "jdbc:postgresql://localhost/dailybrief",
      databaseUser = "postgres",
      databasePassword = "postgres",
      sessionSecret = "test-session-secret-with-more-than-32-bytes",
      webOrigin = "https://app.example.com",
    )

  private val rows = List(200) { mapOf("id" to "t$it", "title" to "Send invoice $it") }

  private fun Application.probes() {
    routing {
      get("/v1/probe/large") { call.respond(rows) }
      get("/v1/probe/small") { call.respond(rows.take(2)) }
      get("/v1/auth/probe") { call.respond(rows) }
      get("/v1/fixture/probe") { call.respond(rows) }
      get("/v1/probe/text") { call.respondText("plain ".repeat(1000)) }
      post("/v1/probe/echo") { call.respondText(call.receiveText().length.toString()) }
    }
  }

  private fun wire(test: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
    application {
      module(config)
      probes()
    }
    test()
  }

  private suspend fun ApplicationTestBuilder.fetch(path: String, acceptEncoding: String? = "gzip, deflate, br, zstd"): HttpResponse =
    client.get(path) {
      acceptEncoding?.let { header(HttpHeaders.AcceptEncoding, it) }
      header(HttpHeaders.Origin, "https://app.example.com")
    }

  @Test
  fun `a large response is gzipped and unpacks to the same compact JSON`() = wire {
    val plain = fetch("/v1/probe/large", acceptEncoding = null).bodyAsBytes()
    val response = fetch("/v1/probe/large")
    val packed = response.bodyAsBytes()

    assertEquals("gzip", response.headers[HttpHeaders.ContentEncoding])
    assertTrue("gzip saved too little: ${packed.size} of ${plain.size}", packed.size * 4 < plain.size)
    assertArrayEquals(plain, GZIPInputStream(ByteArrayInputStream(packed)).readBytes())
  }

  @Test
  fun `a compressed response varies on both the encoding and the origin`() = wire {
    val response = fetch("/v1/probe/large")
    val vary = response.headers.getAll(HttpHeaders.Vary).orEmpty().joinToString(",").lowercase()

    assertTrue(vary, "accept-encoding" in vary)
    assertTrue(vary, "origin" in vary)
    assertEquals("https://app.example.com", response.headers[HttpHeaders.AccessControlAllowOrigin])
  }

  @Test
  fun `a client that does not take gzip gets plain JSON`() = wire {
    for (accept in listOf(null, "identity", "br", "gzip;q=0", "identity, *;q=0")) {
      val response = fetch("/v1/probe/large", accept)
      assertNull("Accept-Encoding: $accept", response.headers[HttpHeaders.ContentEncoding])
      assertEquals("Accept-Encoding: $accept", '[', response.bodyAsText().first())
    }
  }

  @Test
  fun `small, non-JSON and credential responses are left alone`() = wire {
    for (path in listOf("/v1/probe/small", "/v1/probe/text", "/v1/auth/probe", "/v1/fixture/probe")) {
      assertNull(path, fetch(path).headers[HttpHeaders.ContentEncoding])
    }
  }

  @Test
  fun `a compressed request body is not inflated`() = wire {
    val bomb = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(ByteArray(1_000_000)) } }.toByteArray()
    val length =
      client.post("/v1/probe/echo") {
        header(HttpHeaders.ContentEncoding, "gzip")
        contentType(ContentType.Text.Plain)
        setBody(bomb)
      }.bodyAsText().toInt()

    assertTrue("the server read $length characters from ${bomb.size} bytes", length <= bomb.size)
  }

  @Test
  fun `the wire JSON differs from the contract's in whitespace only`() {
    val value = rows
    val pretty = PlannerApi.json.encodeToString(value)
    val compact = HttpJson.encodeToString(value)

    assertTrue(pretty.contains("\n"))
    assertFalse(compact.contains("\n"))
    assertEquals(PlannerApi.json.parseToJsonElement(pretty), HttpJson.parseToJsonElement(compact))
    assertEquals(PlannerApi.json.configuration.encodeDefaults, HttpJson.configuration.encodeDefaults)
    assertEquals(PlannerApi.json.configuration.ignoreUnknownKeys, HttpJson.configuration.ignoreUnknownKeys)
  }
}
