package com.paa.assistant.core.brain

import com.paa.assistant.core.brain.PersonalMemory.Command
import com.paa.assistant.core.brain.PersonalMemory.Fact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalMemoryTest {
    private val facts = listOf(
        Fact(1, "Food", "I don't eat mushrooms"),
        Fact(2, "Secrets", "My wifi password is example123"),
        Fact(3, "People", "Mom's birthday is on 12 March"),
        Fact(4, "General", "My bike is parked in slot B4"),
    )

    @Test
    fun parsesCommandsButLeavesRemindersAlone() {
        assertEquals(Command.Remember("Food", "I don't eat mushrooms"), PersonalMemory.parse("Remember that I don't eat mushrooms"))
        assertEquals("Secrets", (PersonalMemory.parse("yaad rakhna ki wifi password is abc") as Command.Remember).topic)
        assertNull(PersonalMemory.parse("remember to call mom at 6"))
        assertEquals(Command.Recall("mom"), PersonalMemory.parse("what do you remember about mom?"))
        assertEquals(Command.Recall(null), PersonalMemory.parse("What do you remember"))
        assertEquals(Command.Forget("bike"), PersonalMemory.parse("forget about my bike"))
        assertEquals(Command.ForgetAll, PersonalMemory.parse("forget everything"))
        assertNull(PersonalMemory.parse("order biryani on swiggy"))
    }

    @Test
    fun retrievalPicksTheRelevantFact() {
        assertEquals(listOf(3L), PersonalMemory.relevant(facts, "when is mom birthday").map { it.id })
        assertEquals(4L, PersonalMemory.relevant(facts, "where did I park my bike", 1).single().id)
        assertTrue(PersonalMemory.relevant(facts, "weather tomorrow").isEmpty())
    }

    @Test
    fun secretsNeverGoToTheCloud() {
        val sent = PersonalMemory.forCloud(facts, "what is my wifi password")
        assertTrue(sent.none { "password" in it })
        assertEquals(3, sent.size)
        assertTrue(PersonalMemory.recallText(PersonalMemory.cloudSafe(facts), "wifi").startsWith("I don't remember"))
    }
}
