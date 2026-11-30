package com.adetkov.droid

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Calendar

/*
 * What Dash set for later, where the owner can see it: a wake-up (`droid later`: he comes back to the chat by himself)
 * or a notification (`droid notify --at`). A chat shows its next one under Dash's words; home lists them all under
 * Coming up; either opens them, each with Cancel.
 */

/** When [at] is, the way a person says it: "today 5:30 PM", "tomorrow 9:00", "Mon 9:00", "Dec 20, 10:00". */
fun whenText(at: Long, now: Long = System.currentTimeMillis(), is24: Boolean = false): String {
    val c = Calendar.getInstance().apply { timeInMillis = at }
    val today = Calendar.getInstance().apply { timeInMillis = now }
    fun day(x: Calendar) = x.get(Calendar.YEAR) * 400 + x.get(Calendar.DAY_OF_YEAR)
    val days = run {
        // whole days between the dates (a year's end in between too)
        val a = Calendar.getInstance().apply { timeInMillis = now; set(Calendar.HOUR_OF_DAY, 12); set(Calendar.MINUTE, 0) }
        val b = Calendar.getInstance().apply { timeInMillis = at; set(Calendar.HOUR_OF_DAY, 12); set(Calendar.MINUTE, 0) }
        if (day(a) == day(b)) 0 else Math.round((b.timeInMillis - a.timeInMillis) / 86_400_000.0).toInt()
    }
    val time = java.text.SimpleDateFormat(if (is24) "H:mm" else "h:mm a", java.util.Locale.getDefault()).format(c.time)
    return when {
        days == 0 -> "today $time"
        days == 1 -> "tomorrow $time"
        days in 2..6 -> java.text.SimpleDateFormat("EEE", java.util.Locale.getDefault()).format(c.time) + " $time"
        else -> java.text.SimpleDateFormat(if (c.get(Calendar.YEAR) == today.get(Calendar.YEAR)) "MMM d" else "MMM d, yyyy",
            java.util.Locale.getDefault()).format(c.time) + ", $time"
    }
}

/** What one thing set for later is, in a few words: "I'll check back Mon 9:00 AM", "A reminder today 5:30 PM". */
fun comingText(p: Later.Pending, is24: Boolean, now: Long = System.currentTimeMillis()): String =
    (if (p.note) "A reminder " else "I'll check back ") + whenText(p.at, now, is24)

/** Under Dash's words in a chat: its next thing set for later (and how many more), which opens them all. */
@Composable
fun ComingUpLine(items: List<Later.Pending>, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val first = items.firstOrNull() ?: return
    val is24 = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    Row(modifier.clip(RoundedCornerShape(18.dp)).clickable(onClickLabel = "See what's coming up", onClick = onClick)
        .padding(horizontal = 10.dp, vertical = 6.dp).testTag("coming_up"), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.ic_s_alarm), null, Modifier.size(17.dp), tint = CallText)
        Spacer(Modifier.width(8.dp))
        Text(comingText(first, is24) + if (items.size > 1) "  ·  ${items.size - 1} more" else "",
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold), color = CallText,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * Everything in [items], soonest first: when, and what Dash will do then (his note to himself, or the notification's
 * title), with the chat it's in ([chatName], on home), and Cancel. [onOpen]: go to that chat (null: already there).
 */
@Composable
fun ComingUpSheet(items: List<Later.Pending>, onCancel: (Later.Pending) -> Unit, onDismiss: () -> Unit,
                  chatName: ((String) -> String?)? = null, onOpen: ((String) -> Unit)? = null) {
    val is24 = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    ActionSheet(onDismiss, title = "Coming up") { close ->
        if (items.isEmpty()) Text("Nothing now.", Modifier.padding(horizontal = 24.dp, vertical = 12.dp), color = P.muted)
        items.forEachIndexed { i, p ->
            Column(Modifier.padding(horizontal = 20.dp)) {
                // when first (it's short, so the Cancel beside it never cuts it), then what, and on home which chat
                KitRow(whenText(p.at, is24 = is24).replaceFirstChar { it.uppercase() }, Modifier.testTag("coming_item"),
                    sub = listOfNotNull((if (p.note) "Reminder" else "I'll check back") + p.text.trim().let { if (it.isEmpty()) "" else ": $it" },
                        chatName?.invoke(p.conv)).joinToString(" · "),
                    lead = { IconTile(R.drawable.ic_s_alarm) }, line = i > 0,
                    onClick = onOpen?.let { go -> { close(); go(p.conv) } }) {
                    KitChip("Cancel", { onCancel(p) }, Modifier.padding(start = 8.dp), tag = "coming_cancel")
                }
            }
        }
    }
}

/**
 * Under Dash's words after an answer, while his screen stays open for the owner's reply (it keeps the phone from
 * sleeping): how much longer, and Close. Minutes, not a ticking clock: it's calm.
 */
@Composable
fun HeldLine(closesAt: Long, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val now by androidx.compose.runtime.produceState(System.currentTimeMillis(), closesAt) {
        while (true) { value = System.currentTimeMillis(); kotlinx.coroutines.delay(15_000) }
    }
    val min = ((closesAt - now + 59_999) / 60_000).coerceAtLeast(1)
    // (as the line above it: an icon, then its words, so the two read as one list)
    Row(modifier.padding(horizontal = 10.dp, vertical = 4.dp).testTag("held_line"), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.ic_screen), null, Modifier.size(17.dp), tint = P.muted)
        Spacer(Modifier.width(8.dp))
        Text("My screen stays open $min more min", Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp), color = P.muted,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("  ·  ", style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp), color = P.faint)
        Text("Close", Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClickLabel = "Close my screen", onClick = onClose)
            .padding(horizontal = 4.dp, vertical = 2.dp).testTag("held_close"),
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold), color = CallText)
    }
}
