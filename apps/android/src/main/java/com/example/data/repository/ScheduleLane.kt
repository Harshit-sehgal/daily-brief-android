package com.example.data.repository

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The one lane every sync and every event edit commits through.
 *
 * A sync reads its sources without holding the lane, because a slow network would otherwise make
 * each edit wait for it, for up to twenty seconds a request. What it read may therefore be older
 * than an edit made meanwhile, so the lane writes down which rows were edited since the read began
 * and hands them to the commit, which leaves those rows alone (`SyncMergePolicy.reconcile`).
 *
 * The note is taken before the read starts and under the same lock as the edits. An edit is
 * therefore either finished before the read, which then sees it, or noted. The note lives in memory
 * only: if the process dies, so does the read it protects against.
 */
internal class ScheduleLane {
  /** One sync at a time, or an older read could commit after a newer one. Edits never take it. */
  private val syncs = Mutex()
  private val commits = Mutex()

  /** Rows edited since the current sync began reading; null when there is none. */
  @Volatile private var edited: MutableSet<String>? = null

  private val notes =
    object : Edit {
      override fun touch(id: String) {
        edited?.add(id)
      }
    }

  interface Edit {
    /** Notes that this edit writes or deletes the row [id], here or at its source. */
    fun touch(id: String)
  }

  suspend fun <T> edit(block: suspend Edit.() -> T): T = commits.withLock { notes.block() }

  /**
   * Runs [read] while edits go on, then [commit] with what it returned and the ids edited since.
   * [commitLane] is taken before the lane itself, so a caller must not already hold it.
   */
  suspend fun <R, T> sync(
    commitLane: Mutex? = null,
    read: suspend () -> R,
    commit: suspend (read: R, editedIds: Set<String>) -> T,
  ): T =
    syncs.withLock {
      val editedIds = mutableSetOf<String>()
      commits.withLock { edited = editedIds }
      try {
        val result = read()
        if (commitLane == null) commits.withLock { commit(result, editedIds) }
        else commitLane.withLock { commits.withLock { commit(result, editedIds) } }
      } finally {
        edited = null
      }
    }
}
