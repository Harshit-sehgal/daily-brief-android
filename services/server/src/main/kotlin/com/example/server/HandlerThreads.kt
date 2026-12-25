package com.example.server

import com.example.server.db.Db
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.path
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * Where a request's work runs. Every handler here blocks (JDBC, and plain HTTP to Google,
 * Gemini, Stripe and Expo), and left alone it blocks one of Netty's call threads. There is one
 * of those per core and each serves many connections, so a single slow calendar sync made
 * everybody whose connection shared its thread wait for Google too, and one per core stopped
 * the whole service, liveness included.
 *
 * Separate allowances rather than one: calls that wait on another company's server can
 * all be stuck for as long as its timeouts allow, and planning a big board holds a core and a
 * lot of memory. Neither may use up the threads that reading and writing the notebook needs.
 */
internal object HandlerThreads {
  /**
   * Work that needs only this server and its database: as many threads as the pool has
   * connections. A thread beyond that would only wait for one, and Hikari fails that wait after
   * five seconds; what does not fit waits here instead, and is answered. No handler may take a
   * second connection while it holds one, because this many could each hold the one another needs.
   */
  val own = Dispatchers.IO.limitedParallelism(Db.POOL_SIZE, "own")

  /** Work that waits on somebody else's server while a reader waits for a page. */
  val outside = Dispatchers.IO.limitedParallelism(64, "outside")

  /**
   * The long calls: a sync, a copy, a summary, a push to a phone. Apart from [outside], so
   * that Google or Expo going silent on many people at once leaves notes, connections and
   * billing their own threads.
   */
  val errands = Dispatchers.IO.limitedParallelism(64, "errands")

  /** The planner. More at once than there are cores finishes none sooner and only adds memory. */
  val planning = Dispatchers.IO.limitedParallelism(Runtime.getRuntime().availableProcessors().coerceAtLeast(2), "planning")

  private val OUTSIDE_PATHS =
    setOf(
      "/v1/auth/callback",
      "/v1/connections",
      "/v1/billing",
      "/v1/billing/checkout",
      "/v1/account",
    )

  private val ERRAND_PATHS = setOf("/v1/reconcile", "/v1/drive/backup", "/v1/calendar/push", "/v1/summary")

  private val PLANNING_PATHS = setOf("/v1/plan", "/v1/scenarios", "/v1/capacity")

  /** Notes and the connections page wait outside because opening an envelope may be a call to KMS. */
  fun forPath(path: String): CoroutineDispatcher =
    when {
      path in OUTSIDE_PATHS || path.startsWith("/v1/notes/") -> outside
      path in ERRAND_PATHS -> errands
      path in PLANNING_PATHS -> planning
      else -> own
    }
}

internal const val LIVENESS_PATH = "/health/live"

/** Must be installed before the routes, so authentication and the handler both run inside it. */
internal fun Application.runHandlersOffTheEventLoop() {
  intercept(ApplicationCallPipeline.Setup) {
    val path = call.request.path()
    // Liveness touches nothing that blocks. Queued behind busy work it would report a slow
    // server as a dead one, and get it restarted.
    if (path == LIVENESS_PATH) return@intercept
    withContext(HandlerThreads.forPath(path)) { proceed() }
  }
}

/**
 * Starts work nobody waits for: the answer to the request does not depend on it, so neither
 * its slowness nor its failure may reach the reader. Started on the application, whose stop
 * waits a few seconds for it as it does for requests.
 */
internal fun CoroutineScope.afterwards(work: () -> Unit): Job = launch(HandlerThreads.errands) { runCatching(work) }

/**
 * Lets two requests for the same thing go one after the other and unrelated ones side by side.
 * One call thread used to do this by accident on a one-core server. The waiting request
 * suspends, so it holds no thread. For work that spans calls to another company's server,
 * where a database lock would hold a connection for as long as they take.
 */
internal class Turns {
  private val locks = Array(1024) { Mutex() }

  /** The lock for [key]. Now and then two keys share one, which only makes them queue. */
  fun of(key: String): Mutex = locks[Math.floorMod(key.hashCode(), locks.size)]
}
