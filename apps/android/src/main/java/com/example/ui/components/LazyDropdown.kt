package com.example.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.DropdownMenu
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.ui.theme.LocalWindowHeightDp

/**
 * A dropdown whose options may be every task on a plan.
 *
 * Material's menu is a plain column: it composes and measures every option before it shows one, so
 * a plan of a few thousand tasks froze the phone for as long as that took. Beyond
 * [LAZY_DROPDOWN_THRESHOLD] options, only the ones on screen are built. A shorter menu keeps the
 * plain column, because that is what lets it be exactly as wide and as tall as its options.
 *
 * [option] draws the option at an index, counted from zero.
 */
@Composable
internal fun OptionsDropdownMenu(
  expanded: Boolean,
  onDismissRequest: () -> Unit,
  optionCount: Int,
  option: @Composable (index: Int) -> Unit,
) {
  DropdownMenu(expanded = expanded, onDismissRequest = onDismissRequest) {
    if (optionCount <= LAZY_DROPDOWN_THRESHOLD) {
      repeat(optionCount) { index -> option(index) }
    } else {
      // The menu scrolls and sizes itself to its content, and a lazy list can answer neither
      // question about itself. A fixed box answers both on its behalf. Half the window leaves the
      // menu room to open above or below its button without having to scroll as well.
      Box(Modifier.size(width = LazyMenuWidth, height = LocalWindowHeightDp.current / 2)) {
        LazyColumn(modifier = Modifier.testTag("options_dropdown_list")) {
          items(optionCount) { index -> option(index) }
        }
      }
    }
  }
}

/** Roughly two screens of options: past this, building them all is the visible cost. */
internal const val LAZY_DROPDOWN_THRESHOLD = 30

/** The widest a Material menu grows, which a menu this long would have reached anyway. */
private val LazyMenuWidth = 280.dp
