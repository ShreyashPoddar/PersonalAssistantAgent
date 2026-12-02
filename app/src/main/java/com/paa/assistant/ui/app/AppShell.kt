package com.paa.assistant.ui.app

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.outlined.CurrencyRupee
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Laptop
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.paa.assistant.core.profile.UserProfile
import com.paa.assistant.data.models.TaskEntity
import com.paa.assistant.ui.main.ActivityCard
import com.paa.assistant.ui.main.HubCard
import com.paa.assistant.ui.main.MeReviewDialog
import com.paa.assistant.ui.main.SosCard
import com.paa.assistant.ui.overlay.VoiceOverlayActivity
import com.paa.assistant.ui.theme.Paa
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private data class Tab(val route: String, val label: String, val icon: ImageVector)
private val tabs = listOf(
    Tab("today", "Today", Icons.Outlined.Home),
    Tab("chats", "Chats", Icons.AutoMirrored.Outlined.Chat),
    Tab("money", "Money", Icons.Outlined.CurrencyRupee),
    Tab("you", "You", Icons.Outlined.Person),
)

/** v2 app: four tabs plus sub-pages. Screens not rebuilt yet open their old versions. */
@Composable
fun AppShell() {
    val nav = rememberNavController()
    val ctx = LocalContext.current
    val entry by nav.currentBackStackEntryAsState()
    val route = entry?.destination?.route
    var openTask by remember { mutableStateOf<TaskEntity?>(null) }
    var openChat by remember { mutableStateOf<ChatSummary?>(null) }
    val talk = { ctx.startActivity(Intent(ctx, VoiceOverlayActivity::class.java)) }

    Column(Modifier.fillMaxSize().background(Paa.Bg).statusBarsPadding()) {
        Box(Modifier.weight(1f)) {
            NavHost(nav, startDestination = "today") {
                composable("today") { TodayScreen(onTalk = talk, onOpenTask = { openTask = it; nav.navigate("task") }) }
                composable("chats") { ChatsScreen(onOpen = { openChat = it; nav.navigate("chat") }, onActivity = { nav.navigate("activity") }) }
                composable("chat") { openChat?.let { ChatDetailScreen(it, onBack = { nav.popBackStack() }) } }
                composable("activity") { SubPage("What PA did", "Every action PA took, and who it may message on its own.", nav) { ActivityCard(Paa.Surface, Paa.Accent, Paa.Text, Paa.Text2) } }
                composable("money") { MoneyScreen() }
                composable("you") { YouScreen(nav) }
                composable("task") { openTask?.let { TaskDetailScreen(it, onBack = { nav.popBackStack() }) } }
                composable("laptop") { SubPage("Laptop link", "Your laptop does PA's thinking. Messages and calls stay between your phone and laptop.", nav) { HubCard(Paa.Surface, Paa.Accent, Paa.Text, Paa.Text2) } }
                composable("sos") { SubPage("Emergency SOS", "Press power 5 times or say \"Oyee PA, help\".", nav) { SosCard(Paa.Surface, Paa.Text, Paa.Text2) } }
                composable("settings") { SettingsScreen(nav) }
                val back = { nav.popBackStack(); Unit }
                composable("set/voice") { VoiceLockPage(back) }
                composable("set/checks") { ChatChecksPage(back) }
                composable("set/screen") { ScreenPage(back) }
                composable("set/alarms") { AlarmsPage(back) }
                composable("set/safety") { SafetyPage(back) }
                composable("set/perms") { PermissionsPage(back) }
                composable("set/ai") { PhoneAiPage(back) }
                composable("set/diag") { DiagnosticsPage(back) }
            }
        }
        if (route in tabs.map { it.route }) TabBar(route) { r ->
            nav.navigate(r) { popUpTo("today") { saveState = true }; launchSingleTop = true; restoreState = true }
        }
    }
}

@Composable
private fun TabBar(current: String?, onPick: (String) -> Unit) {
    Column(Modifier.background(Paa.Bg).navigationBarsPadding()) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(Paa.Line))
        Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 8.dp)) {
            tabs.forEach { t ->
                val on = t.route == current
                Column(
                    Modifier.weight(1f).heightIn(min = 52.dp).clip(RoundedCornerShape(12.dp))
                        .clickable { onPick(t.route) }.semantics { role = Role.Tab; selected = on },
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center
                ) {
                    Icon(t.icon, null, tint = if (on) Paa.Text else Paa.Text3, modifier = Modifier.size(24.dp))
                    Text(t.label, style = Paa.T13.copy(color = if (on) Paa.Text else Paa.Text3, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal))
                }
            }
        }
    }
}

@Composable
private fun BackBar(nav: NavHostController) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { nav.popBackStack() }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back", tint = Paa.Text) }
    }
}

@Composable
private fun SubPage(title: String, subtitle: String, nav: NavHostController, body: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        BackBar(nav)
        Column(Modifier.padding(horizontal = 20.dp)) {
            Text(title, style = Paa.H1)
            Text(subtitle, style = Paa.T15.copy(color = Paa.Text2), modifier = Modifier.padding(top = 6.dp, bottom = 16.dp))
            body()
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun YouScreen(nav: NavHostController) {
    var showMe by remember { mutableStateOf(false) }
    val name = UserProfile.names.firstOrNull()?.replaceFirstChar { it.uppercase() } ?: "You"
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Box(Modifier.size(56.dp).clip(CircleShape).background(Paa.ChipLine), contentAlignment = Alignment.Center) {
                    Text(name.take(1), style = Paa.T21)
                }
                Text(name, style = Paa.T28)
            }
        }
        item { SectionLabel("About you") }
        item { LinkRow(Icons.Outlined.Lightbulb, "What PA knows about you", "Check what PA learned from your chats and screen") { showMe = true } }
        item { SectionLabel("Safety") }
        item { LinkRow(Icons.Outlined.WarningAmber, "Emergency SOS", "Contacts and what PA does in an emergency") { nav.navigate("sos") } }
        item { SectionLabel("Devices") }
        item { LinkRow(Icons.Outlined.Laptop, "Laptop link", "Connect, test or disconnect your laptop") { nav.navigate("laptop") } }
        item { LinkRow(Icons.Outlined.Tune, "Settings", "Voice, replies, calls, permissions and diagnostics", last = true) { nav.navigate("settings") } }
    }
    if (showMe) MeReviewDialog(onClose = { showMe = false })
}

@Composable
private fun LinkRow(icon: ImageVector, title: String, sub: String, last: Boolean = false, onClick: () -> Unit) {
    PaaRow(onClick = onClick, last = last) {
        Box(Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(Paa.Raised), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = Paa.Text2, modifier = Modifier.size(20.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = Paa.T15)
            Text(sub, style = Paa.T13)
        }
    }
}

@Composable
private fun TaskDetailScreen(t: TaskEntity, onBack: () -> Unit, vm: TodayViewModel = hiltViewModel()) {
    val due = t.dueTimestamp
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back", tint = Paa.Text) }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            Text(if (due == null) "Any time" else SimpleDateFormat("EEEE d MMM", Locale.ENGLISH).format(Date(due)), style = Paa.T13)
            if (due != null) Text(SimpleDateFormat("h:mm", Locale.ENGLISH).format(Date(due)), style = Paa.hero(96).copy(color = Paa.Accent))
            Text(t.title, style = Paa.T28, modifier = Modifier.padding(top = 6.dp))
            val from = t.sourceMessage ?: t.aiReason ?: t.description
            if (!from.isNullOrBlank()) PaaCard(Modifier.padding(top = 18.dp)) {
                Text("Where it came from", style = Paa.T13)
                Text(from, style = Paa.T15)
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PrimaryButton("Mark done", { vm.done(t.id); onBack() }, Modifier.weight(1f))
            SecondaryButton("Later", { vm.later(t); onBack() }, Modifier.height(48.dp))
        }
        QuietButton("Delete task", { vm.delete(t.id); onBack() }, Modifier.align(Alignment.CenterHorizontally).padding(bottom = 12.dp))
    }
}
