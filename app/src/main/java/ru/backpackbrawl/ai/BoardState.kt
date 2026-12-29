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
    /** Full Expectimax over every legal swipe and every possible empty-cell spawn. */
    fun bestMove(
        board: BoardState,
        excludedDirections: Set<MoveDirection> = emptySet(),
        spawnLevelWeights: List<Pair<Int, Double>> = listOf(BASE_RAT_LEVEL to 1.0)
    ): PlannedMove? {
        val legal = board.legalMoves().filterNot { it in excludedDirections }
        val validWeights = spawnLevelWeights.filter { it.first >= 0 && it.second > 0.0 && it.second.isFinite() }
        val weightTotal = validWeights.sumOf { it.second }.takeIf { it > 0.0 } ?: 1.0
        val normalizedSpawnWeights = if (validWeights.isEmpty()) listOf(BASE_RAT_LEVEL to 1.0) else
            validWeights.groupBy { it.first }.map { (level, values) -> level to (values.sumOf { it.second } / weightTotal) }
        if (legal.isEmpty()) return null
        val depthLimit = searchDepthForEmptyCount(board.emptyCount())
        val cache = HashMap<SearchKey, Double>(4096)
        var bestPlan: PlannedMove? = null
        for (direction in legal) {
            if (Thread.currentThread().isInterrupted) break
            val result = board.move(direction)
            if (!result.changed) continue
            val future = chanceValue(toSearchCells(result.board), 1, depthLimit, cache, normalizedSpawnWeights)
            val plan = PlannedMove(direction, result, (future + result.merges * MERGE_REWARD).toLong())
            if (bestPlan == null || plan.score > bestPlan.score) bestPlan = plan
        }
        return bestPlan
    }

    /** Keep the nearly-full-board search bounded so the planner always returns a move promptly. */
    internal fun searchDepthForEmptyCount(emptyCount: Int): Int = when {
        emptyCount <= 1 -> CRITICAL_DEPTH
        emptyCount <= 3 -> CROWD_DEPTH
        else -> NORMAL_DEPTH
    }

    private class SearchKey(cells: IntArray, private val depth: Int, private val chance: Boolean) {
        private val state = cells.copyOf()
        private val hash = 31 * (31 * state.contentHashCode() + depth) + chance.hashCode()
        override fun hashCode(): Int = hash
        override fun equals(other: Any?): Boolean =
            other is SearchKey && depth == other.depth && chance == other.chance && state.contentEquals(other.state)
    }

    internal data class SearchMove(val cells: IntArray, val merges: Int, val changed: Boolean)
    private fun toSearchCells(board: BoardState) = IntArray(16) { board.cells[it] ?: EMPTY }

    internal fun searchTransitionForTest(board: BoardState, direction: MoveDirection): SearchMove =
        move(toSearchCells(board), direction)

    internal fun searchLegalityForTest(board: BoardState, direction: MoveDirection): Boolean =
        hasLegalMove(toSearchCells(board), direction)

    private fun move(cells: IntArray, direction: MoveDirection): SearchMove {
        val output = IntArray(16) { EMPTY }
        var merges = 0
        for (line in 0 until 4) {
            var write = 0
            var pending = EMPTY
            for (offset in 0 until 4) {
                val source = when (direction) {
                    MoveDirection.LEFT -> line * 4 + offset
                    MoveDirection.RIGHT -> line * 4 + 3 - offset
                    MoveDirection.UP -> offset * 4 + line
                    MoveDirection.DOWN -> (3 - offset) * 4 + line
                }
                val value = cells[source]
                if (value == EMPTY) continue
                if (pending == EMPTY) {
                    pending = value
                    continue
                }
                val destination = when (direction) {
                    MoveDirection.LEFT -> line * 4 + write
                    MoveDirection.RIGHT -> line * 4 + 3 - write
                    MoveDirection.UP -> write * 4 + line
                    MoveDirection.DOWN -> (3 - write) * 4 + line
                }
                if (pending == value) {
                    output[destination] = value + 1
                    pending = EMPTY
                    merges++
                } else {
                    output[destination] = pending
                    pending = value
                }
                write++
            }
            if (pending != EMPTY) {
                val destination = when (direction) {
                    MoveDirection.LEFT -> line * 4 + write
                    MoveDirection.RIGHT -> line * 4 + 3 - write
                    MoveDirection.UP -> write * 4 + line
                    MoveDirection.DOWN -> (3 - write) * 4 + line
                }
                output[destination] = pending
            }
        }
        return SearchMove(output, merges, !output.contentEquals(cells))
    }

    private fun chanceValue(
        cells: IntArray, depth: Int, depthLimit: Int, cache: MutableMap<SearchKey, Double>,
        spawnWeights: List<Pair<Int, Double>>
    ): Double {
        if (depth > depthLimit) return evaluate(cells)
        val key = SearchKey(cells, depth, true)
        cache[key]?.let { return it }
        var emptyCount = 0
        for (value in cells) if (value == EMPTY) emptyCount++
        if (emptyCount == 0) {
            val value = bestValue(cells, depth, depthLimit, cache, spawnWeights)
            cache[key] = value
            return value
        }
        var total = 0.0
        var worst = Double.POSITIVE_INFINITY
        for (index in cells.indices) {
            if (Thread.currentThread().isInterrupted) return evaluate(cells)
            if (cells[index] == EMPTY) {
                for ((spawnLevel, probability) in spawnWeights) {
                    val spawned = cells.copyOf()
                    spawned[index] = spawnLevel
                    val outcome = bestValue(spawned, depth, depthLimit, cache, spawnWeights)
                    total += outcome * probability
                    if (outcome < worst) worst = outcome
                }
            }
        }
        // Model the empirically observed spawn-level distribution instead of
        // assuming every newly-created rat is always level zero.
        val expected = total / emptyCount
        val value = expected * EXPECTED_OUTCOME_WEIGHT + worst * WORST_CASE_WEIGHT
        cache[key] = value
        return value
    }

    private fun bestValue(
        cells: IntArray, depth: Int, depthLimit: Int, cache: MutableMap<SearchKey, Double>,
        spawnWeights: List<Pair<Int, Double>>
    ): Double {
        if (depth > depthLimit) return evaluate(cells)
        val key = SearchKey(cells, depth, false)
        cache[key]?.let { return it }
        var best = Double.NEGATIVE_INFINITY
        for (direction in MoveDirection.values()) {
            if (Thread.currentThread().isInterrupted) return evaluate(cells)
            val result = move(cells, direction)
            if (!result.changed) continue
            val value = chanceValue(result.cells, depth + 1, depthLimit, cache, spawnWeights) + result.merges * MERGE_REWARD
            if (value > best) best = value
        }
        val value = if (best == Double.NEGATIVE_INFINITY) evaluate(cells) - DEAD_END_PENALTY else best
        cache[key] = value
        return value
    }

    /**
     * Survival-oriented board evaluation. Empty cells and available directions
     * have explicit value; the old fourth-power tile penalty could outweigh
     * space and merge opportunities by several orders of magnitude.
     */
    private fun evaluate(cells: IntArray): Double {
        var maxLevel = -1
        var emptyCount = 0
        for (value in cells) {
            if (value == EMPTY) emptyCount++ else if (value >= 0 && value > maxLevel) maxLevel = value
        }

        val scale = maxOf(15, maxLevel).toDouble()
        var mergePairs = 0.0
        var monotonicityPenalty = 0.0
        val packed = DoubleArray(4)

        for (axis in 0..1) for (line in 0..3) {
            var count = 0
            for (offset in 0..3) {
                val index = if (axis == 0) line * 4 + offset else offset * 4 + line
                val level = cells[index]
                if (level >= 0) packed[count++] = 15.0 * level.toDouble() / scale
            }

            var increasing = 0.0
            var decreasing = 0.0
            for (i in 0 until count - 1) {
                val a = packed[i]
                val b = packed[i + 1]
                if (a == b) mergePairs += 1.0
                val delta = (a - b) * (a - b)
                if (a > b) increasing += delta else decreasing += delta
            }
            monotonicityPenalty += minOf(increasing, decreasing)
        }

        var mobility = 0
        for (direction in MoveDirection.values()) {
            if (hasLegalMove(cells, direction)) mobility++
        }

        var score = emptyCount * EMPTY_REWARD +
            emptyCount * emptyCount * EMPTY_SQUARE_REWARD +
            mergePairs * MERGE_REWARD +
            mobility * MOBILITY_REWARD -
            monotonicityPenalty * MONOTONICITY_WEIGHT

        if (maxLevel >= 0 && CORNER_INDICES.any { cells[it] == maxLevel }) score += CORNER_REWARD
        if (mobility == 0) score -= DEAD_END_PENALTY
        return score
    }

    /** Tests whether compression or an equal pair would change at least one line. */
    private fun hasLegalMove(cells: IntArray, direction: MoveDirection): Boolean {
        for (line in 0 until 4) {
            var previous = EMPTY
            var gapSeen = false
            for (offset in 0 until 4) {
                val index = when (direction) {
                    MoveDirection.LEFT -> line * 4 + offset
                    MoveDirection.RIGHT -> line * 4 + 3 - offset
                    MoveDirection.UP -> offset * 4 + line
                    MoveDirection.DOWN -> (3 - offset) * 4 + line
                }
                val value = cells[index]
                if (value == EMPTY) {
                    gapSeen = true
                } else {
                    if (gapSeen || previous == value) return true
                    previous = value
                }
            }
        }
        return false
    }
    private const val EMPTY = Int.MIN_VALUE
    private const val BASE_RAT_LEVEL = 0
    private const val NORMAL_DEPTH = 2
    private const val CROWD_DEPTH = 3
    private const val CRITICAL_DEPTH = 2
    private const val EMPTY_REWARD = 10_000.0
    private const val EMPTY_SQUARE_REWARD = 1_000.0
    private const val MERGE_REWARD = 4_000.0
    private const val MONOTONICITY_WEIGHT = 22.0
    private const val MOBILITY_REWARD = 2_500.0
    private const val EXPECTED_OUTCOME_WEIGHT = 0.75
    private const val WORST_CASE_WEIGHT = 0.25
    private const val CORNER_REWARD = 4_000.0
    private const val DEAD_END_PENALTY = 200_000.0
    private val CORNER_INDICES = intArrayOf(0, 3, 12, 15)
}
/**
 * Validates board geometry after a swipe. The slide/merge simulation determines
 * which cells must remain occupied; one additional occupied cell is the random
 * spawn. A wrong recognized level is treated as a vision-label error and learned
 * from the deterministic expected board instead of rejecting the whole transition.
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
            if (index in mergeIndices && actual.level == null) continue
            if (actual.kind != CellKind.OCCUPIED || actual.confidence < minimumConfidence) return false
        }
        return true
    }

    /**
     * Detects a swipe that produced only the game's random spawn while every
     * pre-existing rat stayed in the same cell at the same level. Such a frame
     * change is NOT proof that the requested direction moved the board.
     */
    fun isSpawnOnlyTransition(
        before: BoardState,
        observed: List<CellObservation>
    ): Boolean {
        if (observed.size != 16 || observed.any { it.kind == CellKind.UNKNOWN }) return false
        if (observed.indices.any { observed[it].index != it }) return false

        var spawned = 0
        for (index in 0 until 16) {
            val previousLevel = before.cells[index]
            val current = observed[index]
            if (previousLevel != null) {
                if (current.kind != CellKind.OCCUPIED || current.level != previousLevel) return false
            } else {
                when (current.kind) {
                    CellKind.EMPTY -> Unit
                    CellKind.OCCUPIED -> spawned++
                    CellKind.UNKNOWN -> return false
                }
            }
        }
        // Spawn level is unrestricted: new rats can depend on the current board's maximum.
        return spawned == 1
    }
}
