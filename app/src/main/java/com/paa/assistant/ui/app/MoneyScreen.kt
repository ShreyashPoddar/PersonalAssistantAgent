package com.paa.assistant.ui.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.paa.assistant.ui.main.MoneyViewModel
import com.paa.assistant.ui.theme.Paa
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private fun rupees(p: Long) = "₹" + String.format(Locale.ENGLISH, "%,d", p / 100)
private val monthName = SimpleDateFormat("MMMM", Locale.ENGLISH)
private val dm = SimpleDateFormat("d MMM", Locale.ENGLISH)
private val hma = SimpleDateFormat("h:mm a", Locale.ENGLISH)

@Composable
fun MoneyScreen(vm: MoneyViewModel = hiltViewModel()) {
    val txns by vm.thisMonth.collectAsStateWithLifecycle(initialValue = emptyList())
    val owed by vm.owed.collectAsStateWithLifecycle(initialValue = emptyList())
    val status by vm.status.collectAsStateWithLifecycle()
    val now = remember { System.currentTimeMillis() }
    val debits = txns.filter { it.direction == "DEBIT" }
    val spent = debits.sumOf { it.amountPaise }

    // last 14 days of spend
    val day0 = remember(now) {
        Calendar.getInstance().apply { timeInMillis = now; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis
    }
    val perDay = (13 downTo 0).map { back -> val s = day0 - back * 86_400_000L; debits.filter { it.at in s until s + 86_400_000L }.sumOf { it.amountPaise } }
    val top = (perDay.maxOrNull() ?: 0L).coerceAtLeast(1L)

    LazyColumn(Modifier.fillMaxSize().background(Paa.Bg), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 24.dp)) {
        item {
            Text("${monthName.format(Date(now))} so far", style = Paa.T13)
            // quick count-up when the total changes (~300 ms)
            val shown = remember { androidx.compose.animation.core.Animatable(0f) }
            androidx.compose.runtime.LaunchedEffect(spent) { shown.animateTo(spent.toFloat(), androidx.compose.animation.core.tween(320, easing = androidx.compose.animation.core.FastOutSlowInEasing)) }
            Text(rupees(shown.value.toLong()), style = Paa.hero(64))
            Text("spent, from bank SMS and UPI alerts", style = Paa.T15.copy(color = Paa.Text2))
        }
        item {
            Row(Modifier.fillMaxWidth().height(72.dp).padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Bottom) {
                val grow = remember { androidx.compose.animation.core.Animatable(0f) }
                androidx.compose.runtime.LaunchedEffect(Unit) { grow.animateTo(1f, Motion.settle()) }
                perDay.forEachIndexed { i, v ->
                    Box(Modifier.weight(1f).fillMaxHeight(maxOf(0.06f, v.toFloat() / top * grow.value)).clip(RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp))
                        .background(if (i == perDay.lastIndex) Paa.Accent else Paa.ChipLine))
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                Text(dm.format(Date(day0 - 13 * 86_400_000L)), style = Paa.T13, modifier = Modifier.weight(1f))
                Text("Today ${rupees(perDay.last())}", style = Paa.T13)
            }
        }
        if (owed.isNotEmpty()) {
            item { SectionLabel("Owed") }
            owed.forEach { e ->
                item(key = "o${e.id}") {
                    PaaCard(Modifier.padding(bottom = 8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(if (e.direction == "OWED_TO_ME") "${e.person} owes you" else "You owe ${e.person}", style = Paa.T17)
                                Text(listOfNotNull(e.reason, dm.format(Date(e.createdAt))).joinToString(", "), style = Paa.T13)
                            }
                            Text(rupees(e.amountPaise), style = Paa.hero(21).copy(color = Paa.Text))
                            Chip("Settled", { vm.settle(e) })
                        }
                    }
                }
            }
        }
        item { SectionLabel("Recent") }
        if (txns.isEmpty()) item {
            Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("No spending found yet this month.", style = Paa.T15.copy(color = Paa.Text2))
                SecondaryButton("Read bank SMS", { vm.importSms() })
            }
        }
        txns.sortedByDescending { it.at }.take(30).forEachIndexed { i, t ->
            item(key = t.id) {
                PaaRow(last = i == minOf(txns.size, 30) - 1) {
                    Column(Modifier.weight(1f)) {
                        Text(t.counterparty ?: t.bank, style = Paa.T15)
                        Text(listOfNotNull(t.category, dm.format(Date(t.at)) + ", " + hma.format(Date(t.at)).lowercase()).joinToString(" · "), style = Paa.T13)
                    }
                    Text((if (t.direction == "CREDIT") "+" else "") + rupees(t.amountPaise),
                        style = Paa.hero(17).copy(fontSize = 17.sp, color = if (t.direction == "CREDIT") Paa.Text else Paa.Text2))
                }
            }
        }
        if (status.isNotBlank()) item { Text(status, style = Paa.T13, modifier = Modifier.padding(top = 12.dp)) }
    }
}
