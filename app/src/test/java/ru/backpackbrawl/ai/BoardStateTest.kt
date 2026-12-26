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

    @Test fun fullBoardStillChecksAllDirections() {
        val board = BoardState(listOf(0,1,2,3, 3,2,1,0, 0,1,2,3, 3,2,1,0))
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
}
