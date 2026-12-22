package io.github.amitsidhpura.claudebrains.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** A dropped file over the cap is skipped, and the user is told which one and why (6.2). */
class DropLimitTest {
    private val cap = 25L * 1024 * 1024

    @Test fun `a file of exactly the cap is attached, one byte more is not`() {
        assertFalse(DropLimit.tooLarge(cap))
        assertTrue(DropLimit.tooLarge(cap + 1))
    }

    @Test fun `every skipped file is named with its size, and the limit is stated`() {
        assertEquals(
            "big.pdf (40.0 MB)<br>disk.iso (1.5 GB)<br>The limit for a dropped file is 25 MB.",
            DropLimit.message(listOf("big.pdf" to 40L * 1024 * 1024, "disk.iso" to 1536L * 1024 * 1024)),
        )
    }

    @Test fun `a file just over the cap never reads as the cap itself`() {
        assertTrue(DropLimit.message(listOf("a.png" to cap + 1)).startsWith("a.png (25.1 MB)"))
    }

    @Test fun `a file name is text, not markup`() {
        assertTrue(DropLimit.message(listOf("a<b>&.txt" to cap + 1)).startsWith("a&lt;b&gt;&amp;.txt ("))
    }
}
