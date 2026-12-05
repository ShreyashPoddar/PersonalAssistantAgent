package com.paa.assistant.core.brain

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppBlueprintTest {
    @Test fun rupeesToPaise() {
        assertEquals(125_000L, AppBlueprint.paise("1250"))
        assertEquals(750_000L, AppBlueprint.paise("₹7,500"))
        assertEquals(120_000L, AppBlueprint.paise("1.2k"))
        assertNull(AppBlueprint.paise("abc"))
        assertNull(AppBlueprint.paise("0"))
    }

    @Test fun editsAndUndo() {
        assertTrue(AppBlueprint.looksLikeEdit("change 7500 to 1250 obviously"))
        assertTrue(AppBlueprint.looksLikeEdit("the 7500 was actually 1250"))
        assertTrue(AppBlueprint.looksLikeEdit("turn off alarms"))
        assertFalse(AppBlueprint.looksLikeEdit("remind me to call mom at 7"))
        assertTrue(AppBlueprint.isUndo("undo"))
        assertTrue(AppBlueprint.isUndo("Undo that!"))
        assertFalse(AppBlueprint.isUndo("undo my 7pm task"))
    }

    @Test fun setWithoutFieldIsSplit() {
        val o = JSONObject("""{"op":"set","kind":"txn","id":"sbi-77","amount":"1250","note":"cook"}""")
        val e = AppBlueprint.expand(o)
        assertEquals(listOf("amount", "note"), e.map { it.getString("field") })
        assertEquals("1250", e[0].getString("value"))
        assertEquals(1, AppBlueprint.expand(JSONObject("""{"op":"set","kind":"txn","id":"a","field":"note","value":"x"}""")).size)
    }

    @Test fun replyWithoutEditsNeverClaimsAChange() {
        for (say in listOf("Done!", "I've updated the bus payment to 648.", "I have moved it to 11:06", "Got it, I'll remember that.",
                "The task has been deleted.", "Okay, done.", "Your alarm is now set for 7.", "I’ve noted it."))
            assertEquals(say, AppBlueprint.NOT_DONE, AppBlueprint.honest(say))
        for (say in listOf("Which payment do you mean? 1) 1298 on 5 Dec  2) 648 on 4 Dec", "You spent 2,340 on food this week.",
                "Should I set it for 7 am?", "Nothing is due today."))
            assertEquals(say, AppBlueprint.honest(say))
    }
}

class PaAgentClaimTest {
    @Test fun claims() {
        assertTrue(PaAgent.claimsChange("Done, I've updated that payment to 1250."))
        assertTrue(PaAgent.claimsChange("I have removed the reminder."))
        assertFalse(PaAgent.claimsChange("I can't change how the app looks; ask on your laptop to have the app changed."))
        assertFalse(PaAgent.claimsChange("Which one? 1) Rs 7500  2) Rs 1298"))
    }
}
