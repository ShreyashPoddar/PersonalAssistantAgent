package com.paa.assistant.ui.main

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.paa.assistant.core.messaging.ContactResolver
import com.paa.assistant.data.db.AuditDao
import com.paa.assistant.data.db.ContactRuleDao
import com.paa.assistant.data.models.ContactRuleEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

@HiltViewModel
class ActivityViewModel @Inject constructor(
    audit: AuditDao,
    private val rules: ContactRuleDao,
    private val settings: com.paa.assistant.core.agent.AgentSettings
) : ViewModel() {
    val trustAll = kotlinx.coroutines.flow.MutableStateFlow(settings.trustAllContacts)

    fun setTrustAll(on: Boolean) {
        settings.trustAllContacts = on
        trustAll.value = on
    }

    val recent = audit.recent(50)
    val contactRules = rules.all()

    fun setMode(rule: ContactRuleEntity, mode: String) = viewModelScope.launch {
        rules.upsert(rule.copy(outward = mode, updatedAt = System.currentTimeMillis()))
    }

    /** A rule for a contact not messaged yet: the first message still needs a fingerprint. */
    fun add(name: String) = viewModelScope.launch {
        val key = name.trim().lowercase()
        if (key.isNotEmpty() && rules.get(key) == null) rules.upsert(ContactRuleEntity(contactKey = key))
    }
}
