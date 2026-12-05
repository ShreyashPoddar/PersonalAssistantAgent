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
import androidx.compose.foundation.layout.offset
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
import androidx.compose.material.icons.outlined.School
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
import androidx.compose.ui.graphics.graphicsLayer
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
    Tab("college", "College", Icons.Outlined.School),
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
            NavHost(nav, startDestination = "today",
                enterTransition = Motion.pageIn, exitTransition = Motion.pageOut,
                popEnterTransition = Motion.pagePopIn, popExitTransition = Motion.pagePopOut) {
                composable("today", enterTransition = Motion.tabIn, exitTransition = Motion.tabOut, popEnterTransition = Motion.tabIn, popExitTransition = Motion.tabOut) { TodayScreen(onTalk = { nav.navigate("pa/1") }, onType = { nav.navigate("pa/0") }, onOpenTask = { openTask = it; nav.navigate("task") }) }
                composable("chats", enterTransition = Motion.tabIn, exitTransition = Motion.tabOut, popEnterTransition = Motion.tabIn, popExitTransition = Motion.tabOut) { ChatsScreen(onOpen = { if (it.key.startsWith("PAA|")) nav.navigate("pa/0") else { openChat = it; nav.navigate("chat") } }, onActivity = { nav.navigate("activity") }) }
                composable("pa/{voice}") { e -> PaChatScreen(startVoice = e.arguments?.getString("voice") == "1", onBack = { nav.popBackStack() }) }
                composable("chat") { openChat?.let { ChatDetailScreen(it, onBack = { nav.popBackStack() }) } }
                composable("activity") { ActivityPage({ nav.popBackStack() }) }
                composable("money", enterTransition = Motion.tabIn, exitTransition = Motion.tabOut, popEnterTransition = Motion.tabIn, popExitTransition = Motion.tabOut) { MoneyScreen() }
                composable("you", enterTransition = Motion.tabIn, exitTransition = Motion.tabOut, popEnterTransition = Motion.tabIn, popExitTransition = Motion.tabOut) { YouScreen(nav) }
                composable("task") { openTask?.let { TaskDetailScreen(it, onBack = { nav.popBackStack() }) } }
                composable("laptop") { LaptopPage { nav.popBackStack() } }
                composable("sos") { SosPage({ nav.popBackStack() }) }
                composable("learned") { LearnedPage { nav.popBackStack() } }
                composable("settings") { SettingsScreen(nav) }
                val back = { nav.popBackStack(); Unit }
                composable("set/voice") { VoiceLockPage(back) }
                composable("set/checks") { ChatChecksPage(back) }
                composable("set/screen") { ScreenPage(back) }
                composable("set/alarms") { AlarmsPage(back) }
                composable("set/college") { CollegePage(back) }
                composable("college") { CollegePage() }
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

/** Tab bar: a cream pill slides to the chosen tab on a spring; the icon gives a quick bump. */
@Composable
private fun TabBar(current: String?, onPick: (String) -> Unit) {
    val idx = tabs.indexOfFirst { it.route == current }.coerceAtLeast(0)
    val pos by androidx.compose.animation.core.animateFloatAsState(idx.toFloat(), Motion.snappy(), label = "tabPill")
    val h = rememberHaptics()
    Column(Modifier.background(Paa.Bg).navigationBarsPadding()) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(Paa.Line))
        androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 8.dp)) {
            val w = maxWidth / tabs.size
            // the sliding pill behind the active icon
            Box(
                Modifier.offset(x = w * pos + (w - 56.dp) / 2, y = 2.dp).size(width = 56.dp, height = 30.dp)
                    .clip(RoundedCornerShape(15.dp)).background(Paa.Raised2)
            )
            Row(Modifier.fillMaxWidth()) {
                tabs.forEachIndexed { i, t ->
                    val on = i == idx
                    val src = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
                    val bump by androidx.compose.animation.core.animateFloatAsState(if (on) 1f else 0.92f, Motion.snappy(), label = "bump")
                    val tint by androidx.compose.animation.animateColorAsState(if (on) Paa.Text else Paa.Text3, androidx.compose.animation.core.tween(150), label = "tint")
                    Column(
                        Modifier.weight(1f).heightIn(min = 52.dp).pressSqueeze(src, 0.9f)
                            .clickable(interactionSource = src, indication = null) { if (!on) h.tick(false); onPick(t.route) }
                            .semantics { role = Role.Tab; selected = on },
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Top
                    ) {
                        Box(Modifier.height(34.dp), contentAlignment = Alignment.Center) {
                            Icon(t.icon, null, tint = tint, modifier = Modifier.size(24.dp).graphicsLayer { scaleX = bump; scaleY = bump })
                        }
                        Text(t.label, style = Paa.T13.copy(color = tint, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal))
                    }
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
        item { LinkRow(Icons.Outlined.Lightbulb, "What PA knows about you", "Check what PA learned from your chats and screen") { nav.navigate("learned") } }
        item { SectionLabel("Safety") }
        item { LinkRow(Icons.Outlined.WarningAmber, "Emergency SOS", "Contacts and what PA does in an emergency") { nav.navigate("sos") } }
        item { SectionLabel("Devices") }
        item { LinkRow(Icons.Outlined.Laptop, "Laptop link", "Connect, test or disconnect your laptop") { nav.navigate("laptop") } }
        item { LinkRow(Icons.Outlined.Tune, "Settings", "Voice, replies, calls, permissions and diagnostics", last = true) { nav.navigate("settings") } }
    }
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
