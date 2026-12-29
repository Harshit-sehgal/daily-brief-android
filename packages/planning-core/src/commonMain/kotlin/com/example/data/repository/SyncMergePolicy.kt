package com.example.data.repository

import com.example.data.model.BriefingEvent

/** What one source's read means for the rows already stored. */
data class Reconciliation(
  /** Rows to write: the source's state with the user's own fields carried over. */
  val refreshed: List<BriefingEvent>,
  /** Rows edited while the read was under way, which it may not touch. */
  val kept: List<BriefingEvent>,
  /** Stored rows the source did not return. Only a complete read may remove them. */
  val absent: List<BriefingEvent>,
)

/**
 * What a re-sync is allowed to overwrite.
 *
 * This is the one place where source data and hand edits meet, and getting it
 * wrong silently destroys the user's work — so it is pure, and tested directly
 * rather than only through a database. It moved out of the app (WP-13) so the
 * server's reconciliation worker runs the same policy code: the platform only
 * differs in how a stored row's provider id is recovered ([providerIdOf]).
 *
 * This is the only place that decides what a re-sync may overwrite. Change it
 * with tests.
 */
object SyncMergePolicy {

  /**
   * Rebases [incoming] source rows onto what is already stored.
   *
   * Times and location always track the source of truth. Wording, priority flags
   * and board placement belong to whoever last touched them by hand.
   *
   * [providerIdOf] recovers the provider row id from a stored id — on the device that is
   * `DeviceCalendarSync.providerEventId` (the `device_<id>_<begin>` convention), on the
   * server it is the Google calendar's own row id. The policy itself is platform-neutral.
   */
  fun merge(
    incoming: List<BriefingEvent>,
    existingEvents: List<BriefingEvent>,
    providerIdOf: (BriefingEvent) -> Long?,
  ): List<BriefingEvent> {
    val existingById = existingEvents.associateBy { it.id }
    val existingByProviderId =
      existingEvents
        .mapNotNull { event ->
          providerIdOf(event)?.let { providerId -> providerId to event }
        }
        .groupBy(keySelector = { it.first }, valueTransform = { it.second })

    return incoming.map { fresh ->
      val prior = priorFor(fresh, existingById, existingByProviderId, providerIdOf) ?: return@map fresh
      if (prior.userEdited) {
        fresh.copy(
          title = prior.title,
          description = prior.description,
          isUrgent = prior.isUrgent,
          isDeadline = prior.isDeadline,
          kanbanStatus = prior.kanbanStatus,
          kanbanBoard = prior.kanbanBoard,
          userEdited = true,
        )
      } else {
        fresh.copy(kanbanStatus = prior.kanbanStatus, kanbanBoard = prior.kanbanBoard)
      }
    }
  }

  /**
   * The stored row this incoming one continues.
   *
   * Normally that is the same id. Device rows also match on the provider row id,
   * so an event whose local id changed — a DTSTART edit, or the upgrade that gave
   * non-repeating events a stable id — keeps its edits instead of arriving as a
   * stranger. An ambiguous provider id (several stored instances of one repeating
   * series) is deliberately left unmatched: guessing which instance to inherit
   * from would corrupt the others.
   */
  private fun priorFor(
    fresh: BriefingEvent,
    existingById: Map<String, BriefingEvent>,
    existingByProviderId: Map<Long, List<BriefingEvent>>,
    providerIdOf: (BriefingEvent) -> Long?,
  ): BriefingEvent? =
    existingById[fresh.id]
      ?: providerIdOf(fresh)?.let { providerId -> existingByProviderId[providerId]?.singleOrNull() }

  /**
   * Settles a finished read against rows that may have been edited while it was under way.
   *
   * [incoming] describes the source as it was at some moment during the read. For a row in
   * [editedIds] nobody can say whether that moment was before or after the edit, so the read has
   * no authority over it: an edited row stays exactly as stored, and one that is no longer stored
   * was deleted and must not come back. That is the outcome of the read finishing first and the
   * edit following it. The next sync starts after the edit and settles the row normally.
   *
   * [sameEntry] says whether two stored ids can name the same provider entry, for platforms where
   * one entry's id can change between reads.
   */
  fun reconcile(
    incoming: List<BriefingEvent>,
    existingEvents: List<BriefingEvent>,
    editedIds: Set<String>,
    sameEntry: (String, String) -> Boolean,
    providerIdOf: (BriefingEvent) -> Long?,
  ): Reconciliation {
    val (kept, unedited) = existingEvents.partition { it.id in editedIds }
    val fresh = incoming.filterNot { row -> editedIds.any { sameEntry(it, row.id) } }
    val refreshed = merge(fresh, unedited, providerIdOf)
    val refreshedIds = refreshed.mapTo(mutableSetOf()) { it.id }
    return Reconciliation(
      refreshed = refreshed,
      kept = kept,
      absent = unedited.filterNot { it.id in refreshedIds },
    )
  }

  /** Drops rows from other sources and collapses duplicate ids from one fetch. */
  fun scopedToSources(
    incoming: List<BriefingEvent>,
    sources: List<String>,
  ): List<BriefingEvent> =
    incoming.filter { it.source in sources }.associateBy { it.id }.values.toList()
}
