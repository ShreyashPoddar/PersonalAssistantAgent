package com.paa.assistant.core.brain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnerContextExamTest {
    @Test fun examTitles() {
        listOf("Maths exam", "CT-2 test", "Physics viva", "DSA quiz", "Midsem", "mid sem week", "End Sem: Signals",
            "Lab exam - DLD", "Practical (EM lab)", "Paper presentation", "Interview with recruiter")
            .forEach { assertTrue(it, OwnerContext.isExam(it)) }
    }

    @Test fun nonExamTitles() {
        listOf("Lunch with team", "Gym", "Project meeting", "Testing app build", "Examples sheet", "Quizlet revision", "Papers due")
            .forEach { assertFalse(it, OwnerContext.isExam(it)) }
    }
}
