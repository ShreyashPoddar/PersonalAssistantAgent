package com.paa.assistant.core.brain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PaAgentReplyTest {
    @Test fun undoHintOnlyForRealChanges() {
        assertEquals("Moved it to 5 PM. Say \"undo\" to put it back.",
            PaAgent.finish("Moved it to 5 PM.", wrote = true, changed = true, failed = emptyList()))
        // 'already off': the write succeeded but nothing changed, so there is nothing to undo
        assertFalse(PaAgent.finish("The wake word was already off.", wrote = true, changed = false, failed = emptyList())
            .contains("undo", true))
        // the undo itself puts things back; no second hint
        assertEquals("I put the task back.", PaAgent.finish("I put the task back.", wrote = true, changed = false, failed = emptyList()))
        assertEquals("Done. Say \"undo\" to put it back.", PaAgent.finish("", wrote = true, changed = true, failed = emptyList()))
    }

    @Test fun noClaimWithoutAWrite() {
        assertTrue(PaAgent.finish("Done, deleted it.", wrote = false, changed = false, failed = emptyList())
            .startsWith("I haven't changed anything yet"))
        assertEquals("I couldn't make that change: 2 items fit.",
            PaAgent.finish("Deleted it.", wrote = false, changed = false, failed = listOf("2 items fit")))
        assertTrue(PaAgent.claimsChange("Moved it to Wednesday 5 PM."))
        assertTrue(PaAgent.claimsChange("Sure. Removed the note about college."))
        assertTrue(PaAgent.claimsChange("Your bus payment has been updated to ₹648."))
        assertFalse(PaAgent.claimsChange("Which one should I delete? 1) Gym 2) Rent"))
        assertFalse(PaAgent.claimsChange("You set an alarm for 6 AM yesterday."))
        assertEquals("You paid ₹648 for the bus.", PaAgent.finish(" You paid ₹648 for the bus. ", wrote = false, changed = false, failed = emptyList()))
    }
}
