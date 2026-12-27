package ru.backpackbrawl.ai

/**
 * Pure 4x4 game model. null = empty; non-negative Int = rat evolution stage.
 * There is deliberately no maximum stage.
 */
data class BoardState(val cells: List<Int?>) {
    init { require(cells.size == 16) { "A board must contain exactly 16 cells" } }

    operator fun get(row: Int, col: Int): Int? = cells[row * 4 + col]
    fun isFull(): Boolean = cells.none { it == null }
    fun highestLevel(): Int = cells.filterNotNull().filter { it >= 0 }.maxOrNull() ?: -1
    fun emptyCount(): Int = cells.count { it == null }

    fun move(direction: MoveDirection): MoveResult {
        val output = MutableList<Int?>(16) { null }
        var mergeCount = 0
        val mergedIndices = ArrayList<Int>()
        for (line in 0 until 4) {
            val indices = when (direction) {
                MoveDirection.LEFT -> (0..3).map { line * 4 + it }
                MoveDirection.RIGHT -> (3 downTo 0).map { line * 4 + it }
                MoveDirection.UP -> (0..3).map { it * 4 + line }
                MoveDirection.DOWN -> (3 downTo 0).map { it * 4 + line }
            }
            val packed = indices.mapNotNull { cells[it] }
            val merged = ArrayList<Int>()
            var i = 0
            while (i < packed.size) {
                if (i + 1 < packed.size && packed[i] == packed[i + 1]) {
                    // One merge per tile per swipe; newly created tile cannot merge again in this same swipe.
                    mergedIndices.add(indices[merged.size])
                    merged.add(packed[i] + 1)
                    mergeCount++
                    i += 2
                } else {
                    merged.add(packed[i])
                    i++
                }
            }
            merged.forEachIndexed { pos, value -> output[indices[pos]] = value }
        }
        val next = BoardState(output)
        return MoveResult(next, next.cells != cells, mergeCount, mergedIndices)
    }

    fun legalMoves(): List<MoveDirection> = MoveDirection.values().filter { move(it).changed }
}

enum class MoveDirection { LEFT, RIGHT, UP, DOWN }
data class MoveResult(val board: BoardState, val changed: Boolean, val merges: Int, val mergedIndices: List<Int> = emptyList())
data class PlannedMove(val direction: MoveDirection, val result: MoveResult, val score: Long)

object MovePlanner {
    /**
     * Three-turn expectimax. Player nodes maximize the score; chance nodes model a
     * newly spawned base rat (level 0) in an available cell. The real controller still
     * discards this forecast after every swipe and uses a fresh screenshot as truth.
     *
     * Chance locations are sampled evenly when a board has many empty cells to keep
     * the search responsive on a phone. A transposition table avoids repeated states.
     */
    fun bestMove(board: BoardState, excludedDirections: Set<MoveDirection> = emptySet()): PlannedMove? {
        val legal = board.legalMoves().filterNot { it in excludedDirections }
        if (legal.isEmpty()) return null
        // Match the proven 2048 solver's mobile-friendly search horizon:
        // two player plies normally, one extra when the board is nearly full.
        val depth = if (board.emptyCount() <= 2) 3 else 2
        val cache = HashMap<SearchKey, Double>()
        return legal.mapNotNull { direction ->
            val result = board.move(direction)
            if (!result.changed) return@mapNotNull null
            val future = chanceValue(result.board, depth - 1, cache)
            val immediateMerge = result.merges.toDouble() * MERGE_REWARD
            val score = future + immediateMerge
            PlannedMove(direction, result, score.toLong())
        }.maxByOrNull { it.score }
    }

    private data class SearchKey(val cells: List<Int?>, val depth: Int)

    private fun bestValue(board: BoardState, depth: Int, cache: MutableMap<SearchKey, Double>): Double {
        if (depth <= 0) return evaluate(board)
        val key = SearchKey(board.cells, depth)
        cache[key]?.let { return it }
        var best = Double.NEGATIVE_INFINITY
        for (direction in MoveDirection.values()) {
            val result = board.move(direction)
            if (!result.changed) continue
            val value = chanceValue(result.board, depth - 1, cache) + result.merges * MERGE_REWARD
            if (value > best) best = value
        }
        if (best == Double.NEGATIVE_INFINITY) best = evaluate(board) - DEAD_END_PENALTY
        cache[key] = best
        return best
    }

    private fun chanceValue(board: BoardState, depth: Int, cache: MutableMap<SearchKey, Double>): Double {
        if (depth <= 0) return evaluate(board)
        val empty = board.cells.indices.filter { board.cells[it] == null }
        if (empty.isEmpty()) return bestValue(board, depth, cache)

        val candidates = sampleSpawnCells(empty)
        var total = 0.0
        for (index in candidates) {
            val spawned = board.cells.toMutableList()
            spawned[index] = BASE_RAT_LEVEL
            total += bestValue(BoardState(spawned), depth, cache)
        }
        return total / candidates.size
    }

    /** Evenly spaced deterministic sampling keeps the chance estimate spatially balanced. */
    private fun sampleSpawnCells(empty: List<Int>): List<Int> {
        if (empty.size <= MAX_CHANCE_CELLS) return empty
        val selected = LinkedHashSet<Int>()
        for (slot in 0 until MAX_CHANCE_CELLS) {
            val position = (slot.toDouble() * (empty.size - 1) /
                (MAX_CHANCE_CELLS - 1)).toInt()
            selected.add(empty[position])
        }
        return selected.toList()
    }

    /**
     * Expectimax evaluation adapted from established 2048 solvers:
     * preserve empty space, monotonic rows/columns, nearby merge pairs and a
     * stable corner for the strongest rat. Unknown negative sentinels remain
     * occupied blockers and never contribute to merge potential.
     */
    private fun evaluate(board: BoardState): Double {
        val known = board.cells.filterNotNull().filter { it >= 0 }
        val maxLevel = known.maxOrNull() ?: 0
        var score = board.emptyCount().toDouble() * EMPTY_REWARD
        score += maxLevel.toDouble() * MAX_LEVEL_REWARD

        var mergePotential = 0.0
        var smoothnessPenalty = 0.0
        for (row in 0..3) for (col in 0..3) {
            val value = board[row, col] ?: continue
            if (value < 0) continue
            if (col < 3) {
                val next = board[row, col + 1]
                if (next != null && next >= 0) {
                    if (next == value) mergePotential += ADJACENCY_REWARD
                    smoothnessPenalty += kotlin.math.abs(value - next).toDouble() * SMOOTHNESS_WEIGHT
                }
            }
            if (row < 3) {
                val next = board[row + 1, col]
                if (next != null && next >= 0) {
                    if (next == value) mergePotential += ADJACENCY_REWARD
                    smoothnessPenalty += kotlin.math.abs(value - next).toDouble() * SMOOTHNESS_WEIGHT
                }
            }
        }

        var monotonicPenalty = 0.0
        for (line in 0..3) {
            monotonicPenalty += lineMonotonicPenalty((0..3).map { board[line, it] })
            monotonicPenalty += lineMonotonicPenalty((0..3).map { board[it, line] })
        }

        val corners = intArrayOf(0, 3, 12, 15)
        val cornerBonus = if (corners.any { board.cells[it] == maxLevel }) CORNER_REWARD else 0.0
        return score + mergePotential + cornerBonus -
            smoothnessPenalty - monotonicPenalty * MONOTONIC_WEIGHT
    }

    private fun lineMonotonicPenalty(values: List<Int?>): Double {
        val packed = values.filterNotNull().filter { it >= 0 }
        if (packed.size < 2) return 0.0
        var increasing = 0.0
        var decreasing = 0.0
        for (i in 0 until packed.lastIndex) {
            val delta = (packed[i + 1] - packed[i]).toDouble()
            if (delta > 0.0) increasing += delta else decreasing -= delta
        }
        return minOf(increasing, decreasing)
    }

    private const val BASE_RAT_LEVEL = 0
    private const val MAX_CHANCE_CELLS = 4
    private const val MERGE_REWARD = 1_200.0
    private const val EMPTY_REWARD = 2_700.0
    private const val MAX_LEVEL_REWARD = 180.0
    private const val ADJACENCY_REWARD = 420.0
    private const val SMOOTHNESS_WEIGHT = 18.0
    private const val MONOTONIC_WEIGHT = 24.0
    private const val CORNER_REWARD = 1_100.0
    private const val DEAD_END_PENALTY = 20_000.0
}

/**
 * Validates the deterministic board after a swipe. At most one additional
 * occupied cell is allowed for the game's post-move spawn. Unknown levels are
 * tolerated only at predicted merge destinations so they can be learned safely.
 */
internal object MoveTransitionVerifier {
    fun matches(
        expected: BoardState,
        observed: List<CellObservation>,
        mergeIndices: Set<Int>,
        minimumConfidence: Float = 0.25f
    ): Boolean {
        if (expected.cells.size != 16 || observed.size != 16) return false
        // Observations must retain their exact row-major cell indices; otherwise a malformed
        // frame could make the verifier compare a rat against the wrong square.
        if (observed.indices.any { observed[it].index != it }) return false
        if (observed.any { it.kind == CellKind.UNKNOWN }) return false
        val expectedOccupied = expected.cells.indices.filter { expected.cells[it] != null }.toSet()
        // A merge destination must be one of the deterministic occupied cells.
        if (mergeIndices.any { it !in expectedOccupied }) return false
        val actualOccupied = observed.filter { it.kind == CellKind.OCCUPIED }.map { it.index }.toSet()
        if (!actualOccupied.containsAll(expectedOccupied)) return false
        // The game adds at most one random piece after a successful swipe.
        if ((actualOccupied - expectedOccupied).size > 1) return false

        for (index in expectedOccupied) {
            val actual = observed[index]
            val expectedLevel = expected.cells[index] ?: continue
            if (index in mergeIndices && actual.level == null) continue
            if (actual.level != expectedLevel || actual.confidence < minimumConfidence) return false
        }
        return true
    }
}
