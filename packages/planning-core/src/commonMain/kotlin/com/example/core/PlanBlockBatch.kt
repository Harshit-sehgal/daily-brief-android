package com.example.core

import com.example.data.model.PlanBlock
import com.example.data.model.PlanDependency
import com.example.data.model.PlanItem

/**
 * [PlanBlockPreview]'s refusals for many new blocks on one board, from a single read of it.
 *
 * Handing the preview the whole board again for every block made applying a plan cost
 * proposals x board. Only the first accepted block needs the whole board, and this is why the
 * rest get the same answer from the task and its direct links:
 * - Cycles, duplicate or dangling links and blocks with an invalid duration refuse *every* block, so
 *   one acceptance proves the board has none, and adding a valid block to a known task cannot
 *   create one.
 * - Every other dependency refusal reads the spans of one link's two ends. A new block moves only its
 *   own task's span, so only that task's links can newly fail.
 * - Working time, chunk size and fixed commitments never look at the board at all.
 *
 * Overlaps with other Plan blocks are warnings, not refusals, and are deliberately not reported.
 */
class PlanBlockBatch(
  private val items: List<PlanItem>,
  blocks: List<PlanBlock>,
  private val dependencies: List<PlanDependency>,
) {
  private val itemsById = items.associateBy(PlanItem::id)
  private val allBlocks = blocks.toMutableList()
  private val blocksByItem = blocks.groupByTo(mutableMapOf(), PlanBlock::planItemId)
  private val dependenciesByItem =
    mutableMapOf<String, MutableList<PlanDependency>>().also { byItem ->
      dependencies.forEach { link ->
        byItem.getOrPut(link.predecessorId, ::mutableListOf) += link
        byItem.getOrPut(link.successorId, ::mutableListOf) += link
      }
    }

  /** True once the whole board has been checked and a block accepted against it. */
  private var boardIsSound = false

  /** Why this block may not be written, in the preview's own words and order. Empty accepts it. */
  fun blockingIssues(
    item: PlanItem,
    proposedStart: Long,
    proposedEnd: Long,
    fixedCommitments: List<WorkingInterval>,
    workSchedule: WorkingCalendarSpec,
  ): List<PlanBlockIssue> {
    val links = if (boardIsSound) dependenciesByItem[item.id].orEmpty() else dependencies
    val related =
      if (boardIsSound) {
        links.flatMapTo(linkedSetOf(item.id)) { listOf(it.predecessorId, it.successorId) }
      } else {
        emptySet()
      }
    val preview =
      PlanBlockPreview.evaluate(
        item = item,
        blockId = null,
        proposedStart = proposedStart,
        proposedEnd = proposedEnd,
        items = if (boardIsSound) related.mapNotNull(itemsById::get) else items,
        blocks = if (boardIsSound) related.flatMap { blocksByItem[it].orEmpty() } else allBlocks,
        fixedCommitments = fixedCommitments,
        dependencies = links,
        workSchedule = workSchedule,
      )
    if (preview.canCommit) boardIsSound = true
    return preview.issues.filter(PlanBlockIssue::blocking)
  }

  /** The position that appends a block after the task's existing ones. */
  fun nextPosition(itemId: String): Int =
    (blocksByItem[itemId]?.maxOfOrNull(PlanBlock::position) ?: -1) + 1

  /** Makes an accepted block part of the board the next one is checked against. */
  fun add(block: PlanBlock) {
    require(block.endAt > block.startAt) { "A plan block must end after it starts" }
    require(block.planItemId in itemsById) { "That task is unavailable" }
    allBlocks += block
    blocksByItem.getOrPut(block.planItemId, ::mutableListOf) += block
  }
}
