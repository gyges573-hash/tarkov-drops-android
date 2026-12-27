package com.tarkovdrops.auto.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {

    @Test
    fun semverComparisonWorksCorrectly() {
        assertTrue(UpdateChecker.isNewerVersion("v3.4.0", "3.3.2"))
        assertTrue(UpdateChecker.isNewerVersion("v3.10.0", "3.4.0"))
        assertTrue(UpdateChecker.isNewerVersion("4.0.0", "3.9.9"))
        assertFalse(UpdateChecker.isNewerVersion("v3.4.0", "3.4.0"))
        assertFalse(UpdateChecker.isNewerVersion("v3.3.2", "3.4.0"))
        assertFalse(UpdateChecker.isNewerVersion("invalid", "3.4.0"))
    }
}
