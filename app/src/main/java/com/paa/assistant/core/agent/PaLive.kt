package com.paa.assistant.core.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What PA is doing right now, for the live card on Today. Null = PA is free. */
object PaLive {
    data class Job(val label: String, val title: String, val startedAt: Long = System.currentTimeMillis(), val lastLine: String? = null)

    private val _job = MutableStateFlow<Job?>(null)
    val job: StateFlow<Job?> = _job.asStateFlow()

    fun start(label: String, title: String) { _job.value = Job(label, title) }
    fun line(text: String) { _job.value = _job.value?.copy(lastLine = text) }
    fun end() { _job.value = null }
}
