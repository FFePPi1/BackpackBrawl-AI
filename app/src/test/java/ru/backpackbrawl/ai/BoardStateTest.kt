package ru.backpackbrawl.ai

import org.junit.Assert.*
import org.junit.Test

class BoardStateTest {
    @Test fun mergesEqualNeighboursAndMovesLeft() {
        val board = BoardState(listOf(0,0,null,null, 1,2,null,null, null,null,null,null, null,null,null,null))
        val result = board.move(MoveDirection.LEFT)
        assertTrue(result.changed)
        assertEquals(1, result.merges)
        assertEquals(listOf(1,null,null,null, 1,2,null,null), result.board.cells.take(8))
    }

    @Test fun fourEqualTilesProduceTwoMergesNotAnInstantChain() {
        val board = BoardState(listOf(7,7,7,7, null,null,null,null, null,null,null,null, null,null,null,null))
        val result = board.move(MoveDirection.LEFT)
        assertEquals(2, result.merges)
        assertEquals(listOf(8,8,null,null), result.board.cells.take(4))
        assertEquals(listOf(0,1), result.mergedIndices)
    }

    @Test fun verticalMovesAndMergesUseTheSameRules() {
        val board = BoardState(listOf(3,null,null,null, 3,null,null,null, null,null,null,null, null,null,null,null))
        val result = board.move(MoveDirection.UP)
        assertTrue(result.changed)
        assertEquals(1, result.merges)
        assertEquals(4, result.board[0,0])
        assertEquals(listOf(0), result.mergedIndices)
        assertNull(result.board[1,0])
    }

    @Test fun rightSwipeTracksTheActualMergeDestination() {
        val board = BoardState(listOf(0,0,null,null, null,null,null,null, null,null,null,null, null,null,null,null))
        val result = board.move(MoveDirection.RIGHT)
        assertEquals(1, result.merges)
        assertEquals(3, result.mergedIndices.single())
        assertEquals(1, result.board[0,3])
    }

    @Test fun downSwipeTracksTheActualMergeDestination() {
        val board = BoardState(listOf(null,null,null,null, null,null,null,null, 6,null,null,null, 6,null,null,null))
        val result = board.move(MoveDirection.DOWN)
        assertEquals(1, result.merges)
        assertEquals(12, result.mergedIndices.single())
        assertEquals(7, result.board[3,0])
    }

    @Test fun mergeDestinationsAreCorrectForEveryLineInAllDirections() {
        val horizontal = BoardState(listOf(
            4,4,null,null,
            5,5,null,null,
            6,6,null,null,
            7,7,null,null
        ))
        val left = horizontal.move(MoveDirection.LEFT)
        val right = horizontal.move(MoveDirection.RIGHT)
        assertEquals(listOf(0,4,8,12), left.mergedIndices)
        assertEquals(listOf(3,7,11,15), right.mergedIndices)

        val vertical = BoardState(listOf(
            4,5,6,7,
            4,5,6,7,
            null,null,null,null,
            null,null,null,null
        ))
        val up = vertical.move(MoveDirection.UP)
        val down = vertical.move(MoveDirection.DOWN)
        assertEquals(listOf(0,1,2,3), up.mergedIndices)
        assertEquals(listOf(12,13,14,15), down.mergedIndices)
        assertEquals(4, left.merges)
        assertEquals(4, right.merges)
        assertEquals(4, up.merges)
        assertEquals(4, down.merges)
    }

    @Test fun separatedEqualTilesMergeAfterCompressionInAllDirections() {
        val horizontal = BoardState(listOf(
            9,null,9,null,
            null,null,null,null,
            null,null,null,null,
            null,null,null,null
        ))
        assertEquals(0, horizontal.move(MoveDirection.LEFT).mergedIndices.single())
        assertEquals(3, horizontal.move(MoveDirection.RIGHT).mergedIndices.single())

        val vertical = BoardState(listOf(
            9,null,null,null,
            null,null,null,null,
            9,null,null,null,
            null,null,null,null
        ))
        assertEquals(0, vertical.move(MoveDirection.UP).mergedIndices.single())
        assertEquals(12, vertical.move(MoveDirection.DOWN).mergedIndices.single())
    }

    @Test fun fullBoardStillChecksAllDirections() {
        val board = BoardState(listOf(0,0,2,3, 3,2,1,0, 0,1,2,3, 3,2,1,0))
        assertTrue(board.isFull())
        assertTrue(board.legalMoves().isNotEmpty())
        assertNotNull(MovePlanner.bestMove(board))
    }

    @Test fun noMovesOnlyWhenAllDirectionsAreBlocked() {
        val board = BoardState(listOf(0,1,2,3, 4,5,6,7, 8,9,10,11, 12,13,14,15))
        assertTrue(board.isFull())
        assertTrue(board.legalMoves().isEmpty())
        assertNull(MovePlanner.bestMove(board))
    }

    @Test fun evolutionHasNoHardCodedMaximum() {
        val high = 137
        val board = BoardState(listOf(high,high,null,null, null,null,null,null, null,null,null,null, null,null,null,null))
        val result = board.move(MoveDirection.LEFT)
        assertEquals(high + 1, result.board[0,0])
    }


    @Test fun optimizedSearchSimulatorMatchesTheGameSimulatorOnRandomBoards() {
        val random = kotlin.random.Random(20261227)
        repeat(500) {
            val board = BoardState(List(16) {
                when (random.nextInt(5)) {
                    0, 1 -> null
                    else -> random.nextInt(0, 30)
                }
            })
            for (direction in MoveDirection.values()) {
                val expected = board.move(direction)
                val actual = MovePlanner.searchTransitionForTest(board, direction)
                assertEquals("Board mismatch for $direction on $board", expected.board.cells,
                    actual.cells.map { if (it == Int.MIN_VALUE) null else it })
                assertEquals("Merge count mismatch for $direction on $board", expected.merges, actual.merges)
                assertEquals("Changed flag mismatch for $direction on $board", expected.changed, actual.changed)
                assertEquals("Mobility mismatch for $direction on $board", expected.changed,
                    MovePlanner.searchLegalityForTest(board, direction))
            }
        }
    }

    @Test fun plannerReturnsOnlyLegalMovesAcrossRandomBoards() {
        val random = kotlin.random.Random(20261226)
        repeat(100) {
            val board = BoardState(List(16) {
                if (random.nextInt(4) == 0) null else random.nextInt(0, 12)
            })
            val legal = board.legalMoves()
            val plan = MovePlanner.bestMove(board)
            if (legal.isEmpty()) {
                assertNull(plan)
            } else {
                assertNotNull(plan)
                assertTrue(legal.contains(plan!!.direction))
                assertEquals(board.move(plan.direction), plan.result)
            }
            for (direction in MoveDirection.values()) {
                val result = board.move(direction)
                assertEquals(result.merges, result.mergedIndices.size)
                assertTrue(result.mergedIndices.all { it in 0..15 })
            }
        }
    }

    @Test fun unchangedSwipeIsNotReportedAsLegal() {
        val board = BoardState(listOf(0,1,2,3, 4,5,6,7, 8,9,10,11, 12,13,14,15))
        assertFalse(board.move(MoveDirection.LEFT).changed)
        assertFalse(board.move(MoveDirection.RIGHT).changed)
        assertFalse(board.move(MoveDirection.UP).changed)
        assertFalse(board.move(MoveDirection.DOWN).changed)
    }

    @Test fun plannerNeverChoosesRightWhenEveryRowIsAlreadyAgainstRightWall() {
        val board = BoardState(listOf(
            null, 0, 1, 2,
            null, 3, 4, 5,
            null, 6, 7, 8,
            null, 9, 10, 11
        ))
        assertFalse(board.move(MoveDirection.RIGHT).changed)
        assertTrue(board.move(MoveDirection.LEFT).changed)
        val plan = MovePlanner.bestMove(board)
        assertNotNull(plan)
        assertNotEquals(MoveDirection.RIGHT, plan!!.direction)
        assertTrue(board.move(plan.direction).changed)
    }


    @Test fun plannerSkipsDirectionThatFailedOnTheCurrentBoard() {
        val board = BoardState(listOf(
            0,1,2,3,
            4,5,6,7,
            null,null,0,3,
            null,null,null,1
        ))
        val legal = board.legalMoves()
        assertTrue(legal.isNotEmpty())
        val rejected = legal.first()
        val plan = MovePlanner.bestMove(board, setOf(rejected))
        assertNotNull(plan)
        assertNotEquals(rejected, plan!!.direction)
        assertTrue(legal.contains(plan.direction))
    }

    @Test fun transitionVerifierAllowsOneSpawnButRejectsMultipleExtras() {
        val expected = BoardState(listOf(1,null,null,null, null,null,null,null, null,null,null,null, null,null,null,null))
        fun observations(extra: List<Int>): List<CellObservation> {
            val occupied = (listOf(0) + extra).toSet()
            return (0 until 16).map { index ->
                if (index in occupied) CellObservation(index, CellKind.OCCUPIED, index.toLong(), 0.9f, if (index == 0) 1 else 0)
                else CellObservation(index, CellKind.EMPTY, index.toLong(), 0.9f)
            }
        }
        assertTrue(MoveTransitionVerifier.matches(expected, observations(listOf(7)), emptySet()))
        assertFalse(MoveTransitionVerifier.matches(expected, observations(listOf(7, 11)), emptySet()))
    }

    @Test fun spawnOnlyTransitionIsNotMistakenForDirectionalMovement() {
        val before = BoardState(listOf(
            0,3,1,0,
            3,4,2,null,
            5,4,6,1,
            3,3,0,2
        ))
        val afterSpawn = (0 until 16).map { index ->
            val level = if (index == 7) 8 else before.cells[index]
            if (level == null) CellObservation(index, CellKind.EMPTY, index.toLong(), 0.9f)
            else CellObservation(index, CellKind.OCCUPIED, index.toLong(), 0.9f, level)
        }
        assertTrue(MoveTransitionVerifier.isSpawnOnlyTransition(before, afterSpawn))
    }

    @Test fun spawnOnlyDetectorRejectsAnActualSlideOrMerge() {
        val before = BoardState(listOf(
            0,3,1,0,
            3,4,2,null,
            5,4,6,1,
            3,3,0,2
        ))
        val moved = before.move(MoveDirection.DOWN).board
        val after = moved.cells.mapIndexed { index, level ->
            if (level == null) CellObservation(index, CellKind.EMPTY, index.toLong(), 0.9f)
            else CellObservation(index, CellKind.OCCUPIED, index.toLong(), 0.9f, level)
        }
        assertFalse(MoveTransitionVerifier.isSpawnOnlyTransition(before, after))
    }

    @Test fun transitionVerifierOnlyAllowsUnknownLevelAtPredictedMergeCell() {
        val expected = BoardState(listOf(4,null,null,null, null,null,null,null, null,null,null,null, null,null,null,null))
        val observed = (0 until 16).map { index ->
            when (index) {
                0 -> CellObservation(index, CellKind.OCCUPIED, 0L, 0.1f, null)
                else -> CellObservation(index, CellKind.EMPTY, index.toLong(), 0.9f)
            }
        }
        assertTrue(MoveTransitionVerifier.matches(expected, observed, setOf(0)))
        assertFalse(MoveTransitionVerifier.matches(expected, observed, emptySet()))
    }

    @Test fun transitionVerifierAllowsMisclassifiedLevelButRejectsMissingPiece() {
        val expected = BoardState(listOf(2,1,null,null, null,null,null,null, null,null,null,null, null,null,null,null))
        val wrongLevel = (0 until 16).map { index ->
            when (index) {
                0 -> CellObservation(index, CellKind.OCCUPIED, 0L, 0.9f, 2)
                1 -> CellObservation(index, CellKind.OCCUPIED, 1L, 0.9f, 9)
                else -> CellObservation(index, CellKind.EMPTY, index.toLong(), 0.9f)
            }
        }
        val missing = wrongLevel.map { if (it.index == 1) it.copy(kind = CellKind.EMPTY, level = null) else it }
        assertTrue("A structurally valid move must not be rejected solely because vision mislabeled a rat",
            MoveTransitionVerifier.matches(expected, wrongLevel, emptySet()))
        assertFalse("A predicted occupied cell may not disappear", MoveTransitionVerifier.matches(expected, missing, emptySet()))
    }


    @Test fun transitionVerifierAcceptsOneSpawnAndMultipleLevelMisclassifications() {
        val expected = BoardState(listOf(4,2,null,null, null,null,null,null, null,null,null,null, null,null,null,null))
        val observed = (0 until 16).map { index ->
            when (index) {
                0 -> CellObservation(index, CellKind.OCCUPIED, 0L, 0.9f, 0)
                1 -> CellObservation(index, CellKind.OCCUPIED, 1L, 0.9f, 7)
                8 -> CellObservation(index, CellKind.OCCUPIED, 8L, 0.9f, 3)
                else -> CellObservation(index, CellKind.EMPTY, index.toLong(), 0.9f)
            }
        }
        assertTrue(MoveTransitionVerifier.matches(expected, observed, emptySet()))
    }

    @Test fun transitionVerifierRejectsMisindexedObservations() {
        val expected = BoardState(listOf(2,null,null,null, null,null,null,null, null,null,null,null, null,null,null,null))
        val valid = (0 until 16).map { index ->
            if (index == 0) CellObservation(index, CellKind.OCCUPIED, 0L, 0.9f, 2)
            else CellObservation(index, CellKind.EMPTY, index.toLong(), 0.9f)
        }
        val misindexed = valid.toMutableList().apply {
            this[0] = this[0].copy(index = 1)
            this[1] = this[1].copy(index = 0)
        }
        assertTrue(MoveTransitionVerifier.matches(expected, valid, emptySet()))
        assertFalse(MoveTransitionVerifier.matches(expected, misindexed, emptySet()))
    }

    @Test fun boardStateRejectsBoardsThatAreNotFourByFour() {
        try {
            BoardState(listOf(2, null, null, null))
            fail("A board with fewer than 16 cells must be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected: invalid board dimensions are rejected at construction.
        }
    }

    @Test fun transitionVerifierRejectsMergeIndicesOutsideExpectedBoard() {
        val expected = BoardState(listOf(4,null,null,null, null,null,null,null, null,null,null,null, null,null,null,null))
        val observed = (0 until 16).map { index ->
            if (index == 0) CellObservation(index, CellKind.OCCUPIED, 0L, 0.9f, 4)
            else CellObservation(index, CellKind.EMPTY, index.toLong(), 0.9f)
        }
        assertFalse(MoveTransitionVerifier.matches(expected, observed, setOf(7)))
        assertFalse(MoveTransitionVerifier.matches(expected, observed, setOf(16)))
        assertTrue(MoveTransitionVerifier.matches(expected, observed, setOf(0)))
    }


    @Test fun expectimaxPlannerDoesNotMergeUnresolvedOccupiedRats() {
        val board = BoardState(listOf(-10_000, -10_001, null, null,
            0, 0, null, null,
            null, null, null, null,
            null, null, null, null))
        assertEquals(0, board.highestLevel())
        val result = board.move(MoveDirection.LEFT)
        assertEquals(1, result.merges)
        assertEquals(-10_000, result.board[0,0])
        assertEquals(-10_001, result.board[0,1])
        assertEquals(1, result.board[1,0])
    }

    @Test fun plannerKeepsCriticalSearchBoundedWhenOneOrZeroCellsAreFree() {
        assertEquals(2, MovePlanner.searchDepthForEmptyCount(0))
        assertEquals(2, MovePlanner.searchDepthForEmptyCount(1))
        assertEquals(3, MovePlanner.searchDepthForEmptyCount(2))
        assertEquals(3, MovePlanner.searchDepthForEmptyCount(3))
        assertEquals(2, MovePlanner.searchDepthForEmptyCount(4))
    }

    @Test fun expectimaxPlannerReturnsLegalMoveOnCrowdedBoard() {
        val board = BoardState(listOf(0,1,2,3, 4,5,6,7, 8,9,10,11, 12,13,14,14))
        val plan = MovePlanner.bestMove(board)
        assertNotNull(plan)
        assertTrue(board.legalMoves().contains(plan!!.direction))
    }


    @Test fun plannerSupportsRatLevelsBeyondTheClassic2048BitboardRange() {
        val board = BoardState(listOf(
            999, 999, null, null,
            1000, 998, null, null,
            null, null, null, null,
            null, null, null, null
        ))
        val plan = MovePlanner.bestMove(board)
        assertNotNull(plan)
        assertTrue(board.legalMoves().contains(plan!!.direction))
        assertTrue(plan.result.changed)
    }

    @Test fun ratTemplateMatcherUsesSpatialFeaturesNotOnlyColorHistogram() {
        val brownRat = MutableList(40) { 0f }
        brownRat[0] = 1f
        brownRat[8] = 1f
        brownRat[16] = 1f
        val visuallyDifferentRat = brownRat.toMutableList().apply { this[24] = 1f }

        assertNotNull(BoardRecognizer.matchUserVisualTemplateForTest(mapOf(1 to listOf(brownRat)), brownRat))
        assertNull(
            "A different spatial silhouette must not inherit the only trained rat level",
            BoardRecognizer.matchUserVisualTemplateForTest(mapOf(1 to listOf(brownRat)), visuallyDifferentRat)
        )
    }

    @Test fun ratTemplateMatcherIgnoresSmallPositionShiftsInsideATile() {
        val centered = MutableList(40) { 0f }
        centered[0] = 1f
        centered[8] = 1f
        centered[16] = 1f
        centered[24 + 1 * 4 + 1] = 0.8f
        centered[24 + 1 * 4 + 2] = 0.4f

        val shifted = centered.toMutableList()
        shifted[24 + 1 * 4 + 1] = 0f
        shifted[24 + 1 * 4 + 2] = 0.8f
        shifted[24 + 1 * 4 + 3] = 0.4f

        val result = BoardRecognizer.matchUserVisualTemplateForTest(
            mapOf(1 to listOf(centered)),
            shifted
        )
        assertNotNull("A small within-tile sprite shift must keep the learned level", result)
        assertEquals(1, result!!.first)
    }

    @Test fun ratTemplateMatcherRejectsAmbiguousClasses() {
        val sample = MutableList(40) { 0f }
        sample[0] = 1f
        sample[8] = 1f
        sample[16] = 1f
        val result = BoardRecognizer.matchUserVisualTemplateForTest(
            mapOf(1 to listOf(sample), 2 to listOf(sample.toList())),
            sample
        )
        assertNull("Identical templates with different labels must remain unresolved", result)
    }

    @Test fun plannerUsesObservedSpawnLevelsBeyondLevelZero() {
        val board = BoardState(listOf(
            0, 1, null, null,
            2, 3, null, null,
            null, null, null, null,
            null, null, null, null
        ))
        val plan = MovePlanner.bestMove(
            board,
            emptySet(),
            listOf(0 to 0.25, 4 to 0.50, 9 to 0.25)
        )
        assertNotNull(plan)
        assertTrue(board.legalMoves().contains(plan!!.direction))
        assertTrue(plan.result.changed)
    }

    @Test fun plannerIgnoresInvalidSpawnWeightsAndFallsBackSafely() {
        val board = BoardState(listOf(
            0, 0, null, null,
            null, null, null, null,
            null, null, null, null,
            null, null, null, null
        ))
        val plan = MovePlanner.bestMove(
            board,
            emptySet(),
            listOf(-1 to 5.0, 4 to 0.0, 7 to Double.NaN)
        )
        assertNotNull(plan)
        assertTrue(board.legalMoves().contains(plan!!.direction))
    }

}
