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

    @Test fun unchangedSwipeIsNotReportedAsLegal() {
        val board = BoardState(listOf(0,1,2,3, 4,5,6,7, 8,9,10,11, 12,13,14,15))
        assertFalse(board.move(MoveDirection.LEFT).changed)
        assertFalse(board.move(MoveDirection.RIGHT).changed)
        assertFalse(board.move(MoveDirection.UP).changed)
        assertFalse(board.move(MoveDirection.DOWN).changed)
    }
}
