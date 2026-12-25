package com.example.perf

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Measurement only. */
object MapBench {
  var main by mutableStateOf(false)
  var epoch by mutableIntStateOf(0)
  var countDividers by mutableStateOf(true)
  var rightToLeft by mutableStateOf(false)

  /** So a script can choose the map across a real process death. */
  fun readDeviceSetting(context: android.content.Context) {
    val chosen =
      android.provider.Settings.Global.getString(context.contentResolver, "dailybrief_map")
    if (chosen != null) main = chosen == "main"
  }
}
