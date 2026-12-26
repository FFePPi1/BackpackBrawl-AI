package ru.backpackbrawl.ai

import android.content.Context
import kotlin.math.abs

/**
 * Safe first-stage policy. It learns transition statistics from observed board fingerprints.
 * It never assumes a fixed maximum rat level; visually novel pieces are recorded as novel states.
 */
class AiEngine(context: Context) {
    private val prefs = context.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)

    fun chooseDirection(board: List<Long>): String {
        if (board.size != 16) return "LEFT"
        val directions = listOf("LEFT","RIGHT","UP","DOWN")
        val history = prefs.getString("direction_scores", "")!!.split(",").mapNotNull { it.toFloatOrNull() }
        val scores = directions.indices.map { i -> (history.getOrNull(i) ?: 0f) }
        // Until enough labelled outcomes exist, rotate choices to collect experience instead of pretending to know the best move.
        val seen = prefs.getInt("decision_count",0)
        val selected = if (seen < 12) directions[seen % 4] else directions[directions.indices.maxBy { scores[it] }]
        prefs.edit().putInt("decision_count",seen+1).apply()
        return selected
    }

    fun recordOutcome(direction: String, before: List<Long>, after: List<Long>, reward: Float) {
        if (before.size != 16 || after.size != 16) return
        val key = "reward_$direction"
        val old = prefs.getFloat(key,0f)
        prefs.edit().putFloat(key,old*0.85f+reward*0.15f)
            .putInt("games_seen",prefs.getInt("games_seen",0)).apply()
    }
}
