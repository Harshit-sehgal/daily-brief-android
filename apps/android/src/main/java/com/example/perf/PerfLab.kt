package com.example.perf

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn

/** Measurement branch only: switches between today's code and the candidate fix in one build. */
object PerfLab {
  data class Sample(val name: String, val ms: Double, val thread: String)

  /** Plan maths off the main thread, from one source per input. */
  @Volatile @JvmField var flowFix = false
  /** Schedule map composes only the rows on screen. */
  @Volatile @JvmField var lazyMap = false

  /** Work in progress anywhere, so the harness does not call a busy app settled. */
  val inFlight = AtomicInteger()
  val samples = ConcurrentLinkedQueue<Sample>()

  inline fun <T> time(name: String, block: () -> T): T {
    inFlight.incrementAndGet()
    val start = System.nanoTime()
    try {
      return block()
    } finally {
      samples += Sample(name, (System.nanoTime() - start) / 1e6, Thread.currentThread().name)
      inFlight.decrementAndGet()
    }
  }
}

fun <T> Flow<T>.offMainWhenFixed(): Flow<T> =
  if (PerfLab.flowFix) flowOn(Dispatchers.Default) else this
