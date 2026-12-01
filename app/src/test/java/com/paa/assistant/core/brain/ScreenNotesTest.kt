package com.paa.assistant.core.brain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenNotesTest {
    @Test fun ownersExclusionsAreNeverRead() {
        listOf("com.vivo.gallery", "com.google.android.apps.photos", "org.thoughtcrime.securesms", "com.snapchat.android",
            "com.google.android.keep", "com.vivo.notes", "com.microsoft.office.onenote", "org.torproject.torbrowser",
            "com.paa.assistant", "com.whatsapp", "com.google.android.inputmethod.latin")
            .forEach { assertTrue(it, ScreenNotes.excluded(it)) }
        listOf("com.android.chrome", "com.google.android.youtube", "com.instagram.android", "in.swiggy.android")
            .forEach { assertFalse(it, ScreenNotes.excluded(it)) }
    }
}
