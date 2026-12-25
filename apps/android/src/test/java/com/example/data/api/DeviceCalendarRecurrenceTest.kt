package com.example.data.api

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Whether a row repeats decides both its local id and whether it may be edited or deleted. */
class DeviceCalendarRecurrenceTest {

  @Test
  fun aRuleOrExtraDatesMakeARowRepeat() {
    assertTrue(DeviceCalendarSync.hasRecurrence(rrule = "FREQ=WEEKLY", rdate = null))
    assertTrue(DeviceCalendarSync.hasRecurrence(rrule = null, rdate = "20261230T100000Z"))
    assertTrue(DeviceCalendarSync.hasRecurrence(rrule = "", rdate = "20261230T100000Z"))
  }

  @Test
  fun blankColumnsMeanTheSameAsMissingOnes() {
    assertFalse(DeviceCalendarSync.hasRecurrence(rrule = null, rdate = null))
    assertFalse(DeviceCalendarSync.hasRecurrence(rrule = "", rdate = ""))
    assertFalse(DeviceCalendarSync.hasRecurrence(rrule = " ", rdate = "\n"))
  }
}
