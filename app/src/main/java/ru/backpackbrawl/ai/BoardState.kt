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
     * Bounded Expectimax. Every root direction gets its own equal search budget,
     * so one expensive branch cannot monopolize the Android worker or starve
     * the remaining directions. The live controller re-reads the board after
     * every swipe, so a fast, bounded estimate is safer than an unbounded search.
     */
    fun bestMove(board: BoardState, excludedDirections: Set<MoveDirection> = emptySet()): PlannedMove? {
        val legal = board.legalMoves().filterNot { it in excludedDirections }
        if (legal.isEmpty()) return null

        val depthLimit = if (board.emptyCount() <= 3) CROWD_DEPTH else NORMAL_DEPTH
        return legal.mapNotNull { direction ->
            val result = board.move(direction)
            if (!result.changed) return@mapNotNull null

            // Per-direction budget guarantees fair comparison and a hard upper
            // bound on total search work (at most four times these limits).
            val budget = SearchBudget(MAX_NODES_PER_DIRECTION, SEARCH_TIME_MS)
            val cache = HashMap<SearchKey, Double>()
            val future = chanceValue(result.board, 1, depthLimit, cache, budget)
            val score = future + result.merges.toDouble() * MERGE_REWARD
            PlannedMove(direction, result, score.toLong())
        }.maxByOrNull { it.score }
    }

    private data class SearchKey(val cells: List<Int?>, val depth: Int)

    private class SearchBudget(maxNodes: Int, timeMs: Long) {
        private var remainingNodes = maxNodes
        private val deadlineNanos = System.nanoTime() + timeMs * 1_000_000L

        fun enter(): Boolean {
            if (remainingNodes <= 0 || System.nanoTime() >= deadlineNanos) return false
            remainingNodes--
            return true
        }

        fun expired(): Boolean = remainingNodes <= 0 || System.nanoTime() >= deadlineNanos
    }

    private fun chanceValue(
        board: BoardState,
        depth: Int,
        depthLimit: Int,
        cache: MutableMap<SearchKey, Double>,
        budget: SearchBudget
    ): Double {
        if (depth > depthLimit || !budget.enter()) return evaluate(board)

        val key = SearchKey(board.cells, depth)
        cache[key]?.let { return it }

        val empty = board.cells.indices.filter { board.cells[it] == null }
        if (empty.isEmpty()) return bestValue(board, depth, depthLimit, cache, budget)

        var total = 0.0
        var processed = 0
        for (index in empty) {
            val spawned = board.cells.toMutableList()
            spawned[index] = BASE_RAT_LEVEL
            total += bestValue(BoardState(spawned), depth, depthLimit, cache, budget)
            processed++
            if (budget.expired()) break
        }

        // If the budget expires partway through a chance node, use the current
        // board evaluation for unvisited spawn locations rather than blocking
        // until every branch has been expanded.
        if (processed < empty.size) {
            total += evaluate(board) * (empty.size - processed)
        }
        val value = total / empty.size
        cache[key] = value
        return value
    }

    private fun bestValue(
        board: BoardState,
        depth: Int,
        depthLimit: Int,
        cache: MutableMap<SearchKey, Double>,
        budget: SearchBudget
    ): Double {
        if (depth > depthLimit || !budget.enter()) return evaluate(board)

        var best = Double.NEGATIVE_INFINITY
        for (direction in MoveDirection.values()) {
            if (budget.expired()) break
            val result = board.move(direction)
            if (!result.changed) continue
            val value = chanceValue(
                result.board,
                depth + 1,
                depthLimit,
                cache,
                budget
            ) + result.merges.toDouble() * MERGE_REWARD
            if (value > best) best = value
        }

        return if (best == Double.NEGATIVE_INFINITY) {
            if (budget.expired()) evaluate(board) else evaluate(board) - DEAD_END_PENALTY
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
                tileMassPenalty += Math.pow(value, SUM_POWER)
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
    private const val MAX_NODES_PER_DIRECTION = 320
    private const val SEARCH_TIME_MS = 120L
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
