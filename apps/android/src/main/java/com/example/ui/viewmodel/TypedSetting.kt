package com.example.ui.viewmodel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * A stored setting a person changes by typing.
 *
 * Typing is faster than a database round trip, so what was typed counts at once and is stored behind
 * it, one write per pause instead of one per letter. Until the store repeats the typed text back, an
 * older stored value arriving late is not allowed to replace it.
 *
 * Every member must be called on [scope]'s single thread.
 */
internal class TypedSetting(
  private val scope: CoroutineScope,
  stored: Flow<String>,
  private val saveDelayMs: Long = SAVE_DELAY_MS,
  private val save: suspend (String) -> Unit,
) {
  private data class State(val stored: String = "", val typed: String? = null)

  private val state = MutableStateFlow(State())
  private var unsaved: String? = null
  private var saving: Job? = null

  val value: StateFlow<String> =
    state.map { it.typed ?: it.stored }.stateIn(scope, SharingStarted.Eagerly, "")

  init {
    scope.launch {
      stored.collect { text ->
        // One update, so nobody sees the moment between "typed is stored now" and "stored is new".
        state.update { State(stored = text, typed = it.typed?.takeIf { typed -> typed != text }) }
      }
    }
  }

  fun type(text: String) {
    state.update { it.copy(typed = text) }
    unsaved = text
    saving?.cancel()
    saving =
      scope.launch {
        delay(saveDelayMs)
        saveUnsaved()
      }
  }

  /** Stores what was typed now, for a caller about to store something that must come after it. */
  suspend fun flush() {
    saving?.cancelAndJoin()
    saveUnsaved()
  }

  /** The setting is being replaced by something other than typing; the typed text is over. */
  fun discard() {
    saving?.cancel()
    unsaved = null
    state.update { it.copy(typed = null) }
  }

  private suspend fun saveUnsaved() {
    val text = unsaved ?: return
    save(text)
    // Another letter may have arrived while this one was being written.
    if (unsaved == text) unsaved = null
  }

  private companion object {
    const val SAVE_DELAY_MS = 300L
  }
}
