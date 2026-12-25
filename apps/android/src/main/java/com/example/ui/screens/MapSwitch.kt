package com.example.ui.screens

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import com.example.core.TimeFormatter
import com.example.data.model.BriefingEvent
import com.example.data.model.PlanItem
import com.example.perf.MapBench
import com.example.ui.viewmodel.BriefingViewModel

/** Measurement only: the same call shows main's map or the lazy one. */
@Composable
fun GanttScreen(
  viewModel: BriefingViewModel,
  formatter: TimeFormatter,
  contentPadding: PaddingValues,
  onEditEvent: (BriefingEvent) -> Unit,
  onEditTask: (PlanItem) -> Unit,
  modifier: Modifier = Modifier,
  focused: Boolean = false,
  onExitFocus: (() -> Unit)? = null,
  onEnterFocus: (() -> Unit)? = null,
) {
  val direction = if (MapBench.rightToLeft) LayoutDirection.Rtl else LocalLayoutDirection.current
  CompositionLocalProvider(LocalLayoutDirection provides direction) {
    key(MapBench.epoch) {
      if (MapBench.main) {
        com.example.ui.screens.mainmap.GanttScreen(
          viewModel, formatter, contentPadding, onEditEvent, onEditTask, modifier, focused,
          onExitFocus, onEnterFocus,
        )
      } else {
        LazyGanttScreen(
          viewModel, formatter, contentPadding, onEditEvent, onEditTask, modifier, focused,
          onExitFocus, onEnterFocus,
        )
      }
    }
  }
}
