package com.example.server

import io.ktor.server.application.Application
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * One slow service must not hold up everybody else. The test host has no event loop to block,
 * so these run a real Netty with a single call thread: the smallest server the app is put on.
 */
class HandlerThreadsTest {
  private val config =
    Config(
      databaseUrl = "jdbc:postgresql://localhost/dailybrief",
      databaseUser = "postgres",
      databasePassword = "postgres",
      sessionSecret = "test-session-secret-with-more-than-32-bytes",
    )

  /** Stands in for Google not answering, until the test lets go. */
  private val google = CountDownLatch(1)

  private fun Application.slowRoutes(started: CountDownLatch) {
    fun block() {
      started.countDown()
      google.await(30, TimeUnit.SECONDS)
    }
    routing {
      get("/v1/notes/{day}/stuck") {
        block()
        call.respondText("ok")
      }
      get("/v1/quick") { call.respondText("quick") }
    }
  }

  private fun serving(started: CountDownLatch, test: (get: (String) -> CompletableFuture<HttpResponse<String>>) -> Unit) {
    val server =
      embeddedServer(
        Netty,
        configure = {
          connector {
            host = "127.0.0.1"
            port = 0
          }
          callGroupSize = 1
          workerGroupSize = 1
        },
      ) {
        module(config)
        slowRoutes(started)
      }.start(wait = false)
    try {
      val port = runBlocking { server.engine.resolvedConnectors().first().port }
      val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
      test { path ->
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(20)).GET().build()
        client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
      }
    } finally {
      google.countDown()
      server.stop(0, 1_000)
    }
  }

  @Test
  fun `other requests are answered while many wait on a silent service`() {
    val stuck = 40
    val started = CountDownLatch(stuck)
    serving(started) { get ->
      val waiting = (1..stuck).map { get("/v1/notes/$it/stuck") }
      assertTrue("the slow requests did not run side by side", started.await(10, TimeUnit.SECONDS))

      assertEquals("quick", get("/v1/quick").get(5, TimeUnit.SECONDS).body())
      assertEquals(200, get("/health/live").get(5, TimeUnit.SECONDS).statusCode())

      assertTrue(waiting.none { it.isDone })
      google.countDown()
      waiting.forEach { assertEquals(200, it.get(10, TimeUnit.SECONDS).statusCode()) }
    }
  }

  @Test
  fun `every route that calls another service waits apart from the notebook's own reads`() {
    listOf(
      "/v1/reconcile", "/v1/drive/backup", "/v1/calendar/push", "/v1/connections", "/v1/summary", "/v1/billing",
      "/v1/billing/checkout", "/v1/auth/callback", "/v1/account", "/v1/notes/2026-10-06",
    ).forEach { assertSame(it, HandlerThreads.outside, HandlerThreads.forPath(it)) }
    listOf("/v1/plan", "/v1/scenarios", "/v1/capacity").forEach { assertSame(it, HandlerThreads.planning, HandlerThreads.forPath(it)) }
    listOf("/v1/today", "/v1/tasks", "/v1/tasks/t1", "/v1/plan/r1/apply", "/v1/plan/e1/undo", "/v1/plan-blocks", "/v1/billing/webhook", "/health/ready")
      .forEach { assertSame(it, HandlerThreads.own, HandlerThreads.forPath(it)) }
  }

  @Test
  fun `work done afterwards neither delays the caller nor fails it`() {
    val scope = CoroutineScope(Dispatchers.Default)
    val push = scope.afterwards { google.await(30, TimeUnit.SECONDS) }
    assertTrue("the caller got here while the push was still waiting", push.isActive)
    google.countDown()
    val failing = scope.afterwards { error("Expo push failed") }
    runBlocking {
      push.join()
      failing.join()
    }
    assertFalse("a failed push must not be reported as a failure", failing.isCancelled)
    assertTrue(scope.coroutineContext[Job]!!.isActive)
  }

  @Test
  fun `two requests for one run take turns and other runs do not wait`() =
    runBlocking {
      val turns = Turns()
      val first = turns.of("run-1")
      first.lock()
      assertFalse(turns.of("run-1").tryLock())
      assertTrue(turns.of("run-2").tryLock())
      first.unlock()
      assertTrue(turns.of("run-1").tryLock())
    }
}
