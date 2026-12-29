package com.example.ui.viewmodel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Saves a value that changes faster than storage can take it, one write at a time.
 *
 * Launching a write per keystroke leaves their order to the dispatcher, so an older word could land
 * last and stay. Here the next write starts only after the previous one, and takes the newest value:
 * what was typed in between is skipped, and the last value always is the one that is kept.
 */
internal class LatestWrite<T : Any>(scope: CoroutineScope, write: suspend (T) -> Unit) {
  private val pending = Channel<T>(Channel.CONFLATED)

  init {
    scope.launch { for (value in pending) write(value) }
  }

  fun save(value: T) {
    pending.trySend(value)
  }
}
