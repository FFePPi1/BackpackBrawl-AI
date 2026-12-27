package ru.backpackbrawl.ai

import android.content.Context

/**
 * Deterministic move policy over a decoded board. Random spawns are intentionally not
 * predicted: the caller must capture and decode the board again after every swipe.
 */
class AiEngine(context: Context) {
    private val prefs = context.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)

    fun chooseMove(board: BoardState, excludedDirections: Set<MoveDirection> = emptySet()): PlannedMove? {
        val startedAt = System.nanoTime()
        val plan = MovePlanner.bestMove(board, excludedDirections)
        val durationMs = ((System.nanoTime() - startedAt) / 1_000_000L).coerceAtLeast(0L)
        prefs.edit()
            .putLong("last_planner_duration_ms", durationMs)
            .putLong("last_planner_completed_at_ms", System.currentTimeMillis())
            .putInt("planner_runs", prefs.getInt("planner_runs", 0) + 1)
            .putInt("last_legal_move_count", board.legalMoves().count { it !in excludedDirections })
            .putInt("last_board_empty_count", board.emptyCount())
            .putInt("last_board_max_level", board.highestLevel())
            .putString("last_direction", plan?.direction?.name ?: "NO_MOVES")
            .apply()
        return plan
    }

    fun recordObservedTurn(before: BoardState, after: BoardState, direction: MoveDirection, merges: Int) {
        val turns = prefs.getInt("observed_turns", 0) + 1
        prefs.edit()
            .putInt("observed_turns", turns)
            .putInt("observed_merges", prefs.getInt("observed_merges", 0) + merges)
            .putInt("last_observed_direction", direction.ordinal)
            .putInt("last_before_empty", before.emptyCount())
            .putInt("last_after_empty", after.emptyCount())
            .putInt("last_after_max_level", after.highestLevel())
            .apply()
    }
}
