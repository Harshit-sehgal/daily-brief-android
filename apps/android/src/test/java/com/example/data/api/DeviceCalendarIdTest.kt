package com.example.data.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The local id is the only link between a stored event and the calendar row it
 * came from. If these two stop agreeing, edits stop writing back and every sync
 * inserts duplicates.
 */
class DeviceCalendarIdTest {

  @Test
  fun `a non-repeating event keeps one id whatever its start time`() {
    val morning = DeviceCalendarSync.localId(42L, rawBegin = 1_700_000_000_000L, recurring = false)
    val moved = DeviceCalendarSync.localId(42L, rawBegin = 1_800_000_000_000L, recurring = false)

    assertEquals(morning, moved)
    assertEquals(42L, DeviceCalendarSync.providerEventId(morning))
  }

  @Test
  fun `each occurrence of a repeating event gets its own id`() {
    val monday = DeviceCalendarSync.localId(42L, rawBegin = 1_700_000_000_000L, recurring = true)
    val tuesday = DeviceCalendarSync.localId(42L, rawBegin = 1_700_086_400_000L, recurring = true)

    assertEquals(false, monday == tuesday)
    assertEquals(42L, DeviceCalendarSync.providerEventId(monday))
    assertEquals(42L, DeviceCalendarSync.providerEventId(tuesday))
  }

  @Test
  fun `ids from other sources resolve to no calendar row`() {
    assertNull(DeviceCalendarSync.providerEventId("manual_9f0c-4a"))
    assertNull(DeviceCalendarSync.providerEventId("notion_1234"))
    assertNull(DeviceCalendarSync.providerEventId("sample_standup"))
    // Well-formed prefix, unusable body.
    assertNull(DeviceCalendarSync.providerEventId("device_"))
    assertNull(DeviceCalendarSync.providerEventId("device_not-a-number_1700000000000"))
  }

  @Test
  fun `an entry is the same one before and after it starts repeating`() {
    val single = DeviceCalendarSync.localId(42L, rawBegin = 1L, recurring = false)
    val monday = DeviceCalendarSync.localId(42L, rawBegin = 1L, recurring = true)
    val tuesday = DeviceCalendarSync.localId(42L, rawBegin = 2L, recurring = true)
    val other = DeviceCalendarSync.localId(420L, rawBegin = 1L, recurring = false)

    assertEquals(true, DeviceCalendarSync.sameEntry(single, monday))
    assertEquals(true, DeviceCalendarSync.sameEntry(monday, single))
    assertEquals(true, DeviceCalendarSync.sameEntry(monday, monday))
    assertEquals(false, DeviceCalendarSync.sameEntry(monday, tuesday))
    assertEquals(false, DeviceCalendarSync.sameEntry(single, other))
    assertEquals(true, DeviceCalendarSync.sameEntry("notion_a", "notion_a"))
    assertEquals(false, DeviceCalendarSync.sameEntry("notion_a", "notion_b"))
  }
}
