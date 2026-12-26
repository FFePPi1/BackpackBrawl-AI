package ru.backpackbrawl.ai

/**
 * Pure 4x4 game model. null = empty; non-negative Int = rat evolution stage.
 * There is deliberately no maximum stage.
 */
data class BoardState(val cells: List<Int?>) {
    init { require(cells.size == 16) { "A board must contain exactly 16 cells" } }

    operator fun get(row: Int, col: Int): Int? = cells[row * 4 + col]
    fun isFull(): Boolean = cells.none { it == null }
    fun highestLevel(): Int = cells.filterNotNull().maxOrNull() ?: -1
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
     * Checks every legal first swipe and adds a shallow continuation score.
     * Random spawns are deliberately not fabricated; the real board is re-read after each move.
     */
    fun bestMove(board: BoardState): PlannedMove? {
        return MoveDirection.values().mapNotNull { direction ->
            val result = board.move(direction)
            if (!result.changed) return@mapNotNull null

            val continuation = MoveDirection.values().mapNotNull { nextDirection ->
                val next = result.board.move(nextDirection)
                if (next.changed) evaluate(next) else null
            }.maxOrNull() ?: -40_000L

            val deadEndPenalty = if (result.board.legalMoves().isEmpty()) 60_000L else 0L
            val score = evaluate(result) + continuation / 4L - deadEndPenalty
            PlannedMove(direction, result, score)
        }.maxByOrNull { it.score }
    }

    private fun lineMonotonicPenalty(values: List<Int?>): Long {
        val packed = values.filterNotNull()
        if (packed.size < 2) return 0L
        var increasing = 0L
        var decreasing = 0L
        for (i in 0 until packed.lastIndex) {
            val delta = packed[i + 1] - packed[i]
            if (delta > 0) increasing += delta.toLong()
            else decreasing += -delta.toLong()
        }
        return minOf(increasing, decreasing)
    }

    private fun evaluate(result: MoveResult): Long {
        val b = result.board
        val max = b.highestLevel().coerceAtLeast(0)
        val mergeReward = result.merges.toLong() * 100_000L
        val spaceReward = b.emptyCount().toLong() * 2_000L
        val levelReward = max.toLong() * 500L
        // Keep equal-level pieces close, but avoid scattered high-difference layouts.
        var adjacency = 0L
        var smoothnessPenalty = 0L
        for (r in 0..3) for (c in 0..3) {
            val v = b[r, c] ?: continue
            if (c < 3) b[r, c + 1]?.let { next ->
                if (next == v) adjacency += 120L
                smoothnessPenalty += kotlin.math.abs(v - next).toLong() * 35L
            }
            if (r < 3) b[r + 1, c]?.let { next ->
                if (next == v) adjacency += 120L
                smoothnessPenalty += kotlin.math.abs(v - next).toLong() * 35L
            }
        }

        // Prefer rows/columns that can be kept monotonic in either direction.
        var monotonicPenalty = 0L
        for (line in 0..3) {
            val row = (0..3).map { b[line, it] }
            val column = (0..3).map { b[it, line] }
            monotonicPenalty += lineMonotonicPenalty(row)
            monotonicPenalty += lineMonotonicPenalty(column)
        }

        val corners = listOf(0, 3, 12, 15)
        val cornerBonus = if (corners.any { b.cells[it] == max }) 1_500L else 0L
        return mergeReward + spaceReward + levelReward + adjacency + cornerBonus -
            smoothnessPenalty - monotonicPenalty * 45L
    }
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
        if (observed.size != 16 || observed.any { it.kind == CellKind.UNKNOWN }) return false
        val actualOccupied = observed.filter { it.kind == CellKind.OCCUPIED }.map { it.index }.toSet()
        val expectedOccupied = expected.cells.indices.filter { expected.cells[it] != null }.toSet()
        if (!actualOccupied.containsAll(expectedOccupied)) return false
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



/**
 * Checks the deterministic board produced by a swipe before any online learning.
 * Additional occupied cells may be random spawns; every deterministic tile must
 * remain at its expected destination and retain its expected level.
 */
object BoardTransitionVerifier {
    fun matches(
        expected: BoardState,
        observed: List<CellObservation>,
        mergeIndices: Set<Int>,
        minimumConfidence: Float = 0.25f
    ): Boolean {
        if (observed.size != 16 || mergeIndices.any { it !in 0..15 }) return false
        if (observed.any { it.kind == CellKind.UNKNOWN }) return false

        val expectedOccupied = expected.cells.indices.filter { expected.cells[it] != null }.toSet()
        if (!expectedOccupied.containsAll(mergeIndices)) return false
        val actualOccupied = observed.filter { it.kind == CellKind.OCCUPIED }.map { it.index }.toSet()
        if (!actualOccupied.containsAll(expectedOccupied)) return false

        for (index in expectedOccupied) {
            val expectedLevel = expected.cells[index] ?: return false
            val cell = observed[index]
            if (cell.kind != CellKind.OCCUPIED) return false
            if (cell.level == null) {
                if (index !in mergeIndices) return false
            } else if (cell.level != expectedLevel || cell.confidence < minimumConfidence) {
                return false
            }
        }
        return true
    }
}
