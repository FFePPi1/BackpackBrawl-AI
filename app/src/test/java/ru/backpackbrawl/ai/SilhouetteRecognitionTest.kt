package ru.backpackbrawl.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SilhouetteRecognitionTest {
    @Test
    fun bundledSilhouetteMatcherUsesOutlineInsteadOfBlackColor() {
        // Both references have the same black-sprite color profile. Only their
        // 8x8 foreground masks differ, as happens with the locked evolution forms.
        val upright = listOf(1f, 1f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
        val wide = listOf(1f, 1f, 1f, 1f, 1f, 1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f, 1f, 1f, 0f, 1f, 1f, 1f, 1f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)

        val match = BoardRecognizer.matchSilhouetteForTest(
            upright,
            mapOf(9 to upright, 10 to wide)
        )

        assertNotNull(match)
        assertEquals(9, match!!.first)
    }

    @Test
    fun userVisualMatcherRejectsTheSameAppearanceAssignedToTwoLevels() {
        val sample = List(40) { index ->
            when {
                index < 24 -> if (index % 8 == 0) 1f else 0f
                else -> ((index - 24) % 4) / 4f
            }
        }
        val result = BoardRecognizer.matchUserVisualTemplateForTest(
            mapOf(4 to listOf(sample), 5 to listOf(sample)),
            sample
        )
        assertNull(result)
    }

    @Test
    fun userVisualMatcherAcceptsAnExactUnambiguousSavedSample() {
        val sample = List(40) { index ->
            when {
                index < 24 -> if (index % 8 == 0) 1f else 0f
                else -> ((index - 24) % 4) / 4f
            }
        }
        val result = BoardRecognizer.matchUserVisualTemplateForTest(
            mapOf(4 to listOf(sample)),
            sample
        )
        assertNotNull(result)
        assertEquals(4, result!!.first)
    }

    @Test
    fun ambiguousSilhouetteDoesNotGetAConfidentWrongLevel() {
        val sameShape = listOf(0f, 0f, 0f, 1f, 1f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, 1f, 1f, 0f, 0f, 1f, 1f, 1f, 1f, 1f, 1f, 0f, 0f, 1f, 1f, 1f, 1f, 1f, 1f, 0f, 0f, 1f, 1f, 1f, 1f, 1f, 1f, 0f, 0f, 1f, 1f, 1f, 1f, 1f, 1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
        val result = BoardRecognizer.matchSilhouetteForTest(
            sameShape,
            mapOf(9 to sameShape, 10 to sameShape)
        )
        assertNull(result)
    }
}
