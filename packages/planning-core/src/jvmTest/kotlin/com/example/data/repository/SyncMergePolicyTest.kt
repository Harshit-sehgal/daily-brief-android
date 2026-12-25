package com.example.data.repository

import com.example.data.model.BriefingEvent
import com.example.data.model.EventSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncMergePolicyTest {
  /** The device's `device_<providerId>_<rawBegin>` convention, exactly as in the app. */
  private fun providerIdOf(event: BriefingEvent): Long? {
    if (!event.id.startsWith("device_")) return null
    return event.id.removePrefix("device_").substringBefore('_').toLongOrNull()
  }

  private fun event(
    id: String,
    title: String = "Source title",
    startTime: Long = 1_000L,
    endTime: Long = 2_000L,
    source: String = EventSource.GOOGLE,
    isUrgent: Boolean = false,
    isDeadline: Boolean = false,
    kanbanBoard: String = "Default",
    kanbanStatus: String = "To Do",
    userEdited: Boolean = false,
    description: String? = null,
  ) =
    BriefingEvent(
      id = id,
      title = title,
      startTime = startTime,
      endTime = endTime,
      source = source,
      description = description,
      isDeadline = isDeadline,
      isUrgent = isUrgent,
      kanbanBoard = kanbanBoard,
      kanbanStatus = kanbanStatus,
      userEdited = userEdited,
    )

  @Test
  fun `a hand-edited event keeps its wording and flags but follows source times`() {
    val stored =
      event(
        id = "device_7",
        title = "My wording",
        description = "My note",
        startTime = 1_000L,
        endTime = 2_000L,
        isUrgent = true,
        isDeadline = true,
        kanbanBoard = "Work",
        kanbanStatus = "Doing",
        userEdited = true,
      )
    val fresh = event(id = "device_7", startTime = 5_000L, endTime = 6_000L)

    val merged = SyncMergePolicy.merge(listOf(fresh), listOf(stored), ::providerIdOf).single()

    assertEquals("My wording", merged.title)
    assertEquals("My note", merged.description)
    assertTrue(merged.isUrgent)
    assertTrue(merged.isDeadline)
    assertEquals("Work", merged.kanbanBoard)
    assertEquals("Doing", merged.kanbanStatus)
    assertTrue(merged.userEdited)
    // The source still owns when it happens.
    assertEquals(5_000L, merged.startTime)
    assertEquals(6_000L, merged.endTime)
  }

  @Test
  fun `an untouched event takes the source wording and keeps only its board place`() {
    val stored =
      event(
        id = "device_7",
        title = "Old source title",
        isUrgent = true,
        kanbanBoard = "Work",
        kanbanStatus = "Doing",
        userEdited = false,
      )
    val fresh = event(id = "device_7", title = "New source title")

    val merged = SyncMergePolicy.merge(listOf(fresh), listOf(stored), ::providerIdOf).single()

    assertEquals("New source title", merged.title)
    // Flags the user never set follow the source; where they filed it does not.
    assertEquals(false, merged.isUrgent)
    assertEquals("Work", merged.kanbanBoard)
    assertEquals("Doing", merged.kanbanStatus)
  }

  @Test
  fun `edits survive the upgrade that gave non-repeating events a stable id`() {
    val stored =
      event(id = "device_7_1700000000000", title = "My wording", userEdited = true)
    val fresh = event(id = "device_7", title = "Source title")

    val merged = SyncMergePolicy.merge(listOf(fresh), listOf(stored), ::providerIdOf).single()

    assertEquals("device_7", merged.id)
    assertEquals("My wording", merged.title)
    assertTrue(merged.userEdited)
  }

  @Test
  fun `an ambiguous provider id inherits from nothing rather than the wrong instance`() {
    val storedInstances =
      listOf(
        event(id = "device_7_1", title = "Monday's note", userEdited = true),
        event(id = "device_7_2", title = "Tuesday's note", userEdited = true),
      )
    val fresh = event(id = "device_7", title = "Source title")

    val merged = SyncMergePolicy.merge(listOf(fresh), storedInstances, ::providerIdOf).single()

    assertEquals("Source title", merged.title)
    assertEquals(false, merged.userEdited)
  }

  @Test
  fun `a brand new event passes through untouched`() {
    val fresh = event(id = "device_9", title = "Source title")

    assertEquals(listOf(fresh), SyncMergePolicy.merge(listOf(fresh), emptyList(), ::providerIdOf))
  }

  @Test
  fun `a non-device event only matches on its own id`() {
    val stored = event(id = "notion_a", title = "My wording", source = EventSource.NOTION, userEdited = true)
    val fresh = event(id = "notion_b", title = "Source title", source = EventSource.NOTION)

    val merged = SyncMergePolicy.merge(listOf(fresh), listOf(stored), ::providerIdOf).single()

    assertEquals("Source title", merged.title)
  }

  @Test
  fun `scoping drops other sources and collapses a duplicated id`() {
    val incoming =
      listOf(
        event(id = "device_1", source = EventSource.GOOGLE),
        event(id = "device_1", title = "Repeat of the same row", source = EventSource.GOOGLE),
        event(id = "notion_1", source = EventSource.NOTION),
      )

    val scoped =
      SyncMergePolicy.scopedToSources(incoming, listOf(EventSource.GOOGLE, EventSource.DEVICE))

    assertEquals(1, scoped.size)
    assertEquals("device_1", scoped.single().id)
  }

  private fun reconcile(
    incoming: List<BriefingEvent>,
    existing: List<BriefingEvent>,
    edited: Set<String>,
    sameEntry: (String, String) -> Boolean = { first, second -> first == second },
  ) = SyncMergePolicy.reconcile(incoming, existing, edited, sameEntry, ::providerIdOf)

  @Test
  fun `a row edited during the read keeps the time the user gave it`() {
    val edited = event(id = "device_7", title = "Mine", startTime = 9_000L, userEdited = true)
    val untouched = event(id = "device_8", startTime = 1_000L)

    val result =
      reconcile(
        incoming =
          listOf(event(id = "device_7", startTime = 1_000L), event(id = "device_8", startTime = 3_000L)),
        existing = listOf(edited, untouched),
        edited = setOf("device_7"),
      )

    assertEquals(listOf(edited), result.kept)
    assertEquals(listOf("device_8" to 3_000L), result.refreshed.map { it.id to it.startTime })
    assertEquals(emptyList<BriefingEvent>(), result.absent)
  }

  @Test
  fun `a row deleted during the read does not come back`() {
    val result =
      reconcile(
        incoming = listOf(event(id = "device_7"), event(id = "device_8")),
        existing = listOf(event(id = "device_8")),
        edited = setOf("device_7"),
      )

    assertEquals(listOf("device_8"), result.refreshed.map { it.id })
    assertEquals(emptyList<BriefingEvent>(), result.kept)
  }

  @Test
  fun `a row saved during the read is not absent only because the read missed it`() {
    val saved = event(id = "device_7", userEdited = true)
    val gone = event(id = "device_8")

    val result =
      reconcile(incoming = emptyList(), existing = listOf(saved, gone), edited = setOf("device_7"))

    assertEquals(listOf(saved), result.kept)
    assertEquals(listOf(gone), result.absent)
  }

  @Test
  fun `an edit also holds back the same entry arriving under its other id`() {
    val saved = event(id = "device_7_1", startTime = 9_000L, userEdited = true)

    val result =
      reconcile(
        incoming = listOf(event(id = "device_7", startTime = 1_000L)),
        existing = listOf(saved),
        edited = setOf(saved.id),
        sameEntry = { first, second -> first.startsWith("device_7") && second.startsWith("device_7") },
      )

    assertEquals(emptyList<BriefingEvent>(), result.refreshed)
    assertEquals(listOf(saved), result.kept)
  }

  @Test
  fun `another occurrence does not inherit the wording of one edited during the read`() {
    val saved = event(id = "device_7_1", title = "Mine", userEdited = true)

    val result =
      reconcile(
        incoming = listOf(event(id = "device_7_1"), event(id = "device_7_2")),
        existing = listOf(saved),
        edited = setOf(saved.id),
      )

    assertEquals(listOf("device_7_2" to "Source title"), result.refreshed.map { it.id to it.title })
  }

  @Test
  fun `with no edits a reconciliation is the plain merge`() {
    val stored = listOf(event(id = "device_7", title = "Mine", userEdited = true), event("device_9"))
    val incoming = listOf(event(id = "device_7", startTime = 5_000L), event(id = "device_8"))

    val result = reconcile(incoming, stored, edited = emptySet())

    assertEquals(SyncMergePolicy.merge(incoming, stored, ::providerIdOf), result.refreshed)
    assertEquals(emptyList<BriefingEvent>(), result.kept)
    assertEquals(listOf("device_9"), result.absent.map { it.id })
  }
}
