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
        val observedSpawnCounts = (prefs.getString("observed_spawn_level_counts", "") ?: "")
            .split(",").mapNotNull { token ->
                val pair = token.split(":")
                if (pair.size != 2) null else {
                    val level = pair[0].toIntOrNull()
                    val count = pair[1].toIntOrNull()
                    if (level != null && level >= 0 && count != null && count > 0) level to count.toDouble() else null
                }
            }.toMap()
        // Keep a small level-zero prior until enough real spawns have been observed.
        val spawnWeights = (observedSpawnCounts.keys + 0).distinct().map { level ->
            level to ((observedSpawnCounts[level] ?: 0.0) + if (level == 0) 2.0 else 0.0)
        }
        AiDiagnosticLog.add("МОДЕЛЬ ПОЯВЛЕНИЯ: " + spawnWeights.joinToString { "${it.first}:${"%.2f".format(java.util.Locale.US, it.second)}" })
        val plan = MovePlanner.bestMove(board, excludedDirections, spawnWeights)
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
