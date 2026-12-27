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
     * Expectimax adapted from the strongest practical 2048 search designs:
     * - player nodes choose the best legal swipe;
     * - chance nodes evaluate every empty cell (no four-cell sampling);
     * - a transposition cache avoids repeating the same chance state;
     * - low-probability branches are cut only below a small threshold;
     * - the horizon grows when the board is crowded and dangerous.
     *
     * The rat game model is deliberately kept separate from 2048 assumptions:
     * this game currently spawns one base-level rat (level 0), and the controller
     * throws away the forecast after every swipe and re-reads the real screen.
     */
    fun bestMove(board: BoardState, excludedDirections: Set<MoveDirection> = emptySet()): PlannedMove? {
        val legal = board.legalMoves().filterNot { it in excludedDirections }
        if (legal.isEmpty()) return null

        val depthLimit = if (board.emptyCount() <= 3) CROWD_DEPTH else NORMAL_DEPTH
        val cache = HashMap<SearchKey, Double>()
        return legal.mapNotNull { direction ->
            val result = board.move(direction)
            if (!result.changed) return@mapNotNull null
            val future = chanceValue(result.board, 1.0, 1, depthLimit, cache)
            val score = future + result.merges.toDouble() * MERGE_REWARD
            PlannedMove(direction, result, score.toLong())
        }.maxByOrNull { it.score }
    }

    private data class SearchKey(val cells: List<Int?>, val depth: Int)

    private fun chanceValue(
        board: BoardState,
        probability: Double,
        depth: Int,
        depthLimit: Int,
        cache: MutableMap<SearchKey, Double>
    ): Double {
        if (depth > depthLimit || probability < PROBABILITY_CUTOFF) return evaluate(board)

        val key = SearchKey(board.cells, depth)
        cache[key]?.let { return it }

        val empty = board.cells.indices.filter { board.cells[it] == null }
        if (empty.isEmpty()) return bestValue(board, probability, depth, depthLimit, cache)

        // Unlike the previous implementation, every available spawn position is
        // considered. Sampling only four positions could hide a strategically bad
        // spawn location and make the chosen swipe look better than it really is.
        val branchProbability = probability / empty.size
        var total = 0.0
        for (index in empty) {
            val spawned = board.cells.toMutableList()
            spawned[index] = BASE_RAT_LEVEL
            total += bestValue(BoardState(spawned), branchProbability, depth, depthLimit, cache)
        }
        val value = total / empty.size
        cache[key] = value
        return value
    }

    private fun bestValue(
        board: BoardState,
        probability: Double,
        depth: Int,
        depthLimit: Int,
        cache: MutableMap<SearchKey, Double>
    ): Double {
        if (depth > depthLimit || probability < PROBABILITY_CUTOFF) return evaluate(board)

        var best = Double.NEGATIVE_INFINITY
        for (direction in MoveDirection.values()) {
            val result = board.move(direction)
            if (!result.changed) continue
            val value = chanceValue(
                result.board,
                probability,
                depth + 1,
                depthLimit,
                cache
            ) + result.merges.toDouble() * MERGE_REWARD
            if (value > best) best = value
        }

        // A completely blocked board is worse than any playable board.
        return if (best == Double.NEGATIVE_INFINITY) {
            evaluate(board) - DEAD_END_PENALTY
        } else {
            best
        }
    }

    /**
     * Row/column heuristic inspired by nneonneo's solver:
     * free cells and merge runs are rewarded, while disorder and excessive
     * unmerged tile mass are penalized. Levels are normalized to 0..15 so the
     * evaluator remains numerically stable even when rat levels exceed 15 or 999.
     */
    private fun evaluate(board: BoardState): Double {
        val known = board.cells.filterNotNull().filter { it >= 0 }
        val maxLevel = known.maxOrNull() ?: 0
        val scale = maxOf(15, maxLevel).toDouble()
        fun rank(level: Int): Double = 15.0 * level.toDouble() / scale

        var score = board.emptyCount().toDouble() * EMPTY_REWARD
        if (known.isNotEmpty() && CORNER_INDICES.any { board.cells[it] == maxLevel }) {
            score += CORNER_REWARD
        }

        var mergeRuns = 0.0
        var monotonicityPenalty = 0.0
        var tileMassPenalty = 0.0

        fun evaluateLine(values: List<Int?>) {
            val packed = values.filterNotNull().filter { it >= 0 }.map(::rank)
            if (packed.isEmpty()) return

            for (i in 0 until packed.lastIndex) {
                if (packed[i] == packed[i + 1]) mergeRuns += 1.0
            }

            var increasing = 0.0
            var decreasing = 0.0
            for (i in 0 until packed.lastIndex) {
                val a = packed[i].let { it * it * it * it }
                val b = packed[i + 1].let { it * it * it * it }
                if (packed[i] > packed[i + 1]) increasing += a - b
                else decreasing += b - a
            }
            monotonicityPenalty += minOf(increasing, decreasing)

            for (value in packed) {
                tileMassPenalty += kotlin.math.pow(value, SUM_POWER)
            }
        }

        for (line in 0..3) {
            evaluateLine((0..3).map { board[line, it] })
            evaluateLine((0..3).map { board[it, line] })
        }

        return score +
            mergeRuns * MERGE_REWARD +
            mergeRuns * ADJACENCY_REWARD -
            monotonicityPenalty * MONOTONICITY_WEIGHT -
            tileMassPenalty * SUM_WEIGHT
    }

    private const val BASE_RAT_LEVEL = 0
    private const val NORMAL_DEPTH = 2
    private const val CROWD_DEPTH = 3
    private const val PROBABILITY_CUTOFF = 0.0001
    private const val EMPTY_REWARD = 2_700.0
    private const val MERGE_REWARD = 1_200.0
    private const val ADJACENCY_REWARD = 700.0
    private const val MONOTONICITY_WEIGHT = 47.0
    private const val SUM_POWER = 3.5
    private const val SUM_WEIGHT = 11.0
    private const val CORNER_REWARD = 1_100.0
    private const val DEAD_END_PENALTY = 200_000.0
    private val CORNER_INDICES = intArrayOf(0, 3, 12, 15)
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
