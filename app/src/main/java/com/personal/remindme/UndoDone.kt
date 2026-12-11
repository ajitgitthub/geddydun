package com.personal.remindme

import android.app.TimePickerDialog
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/**
 * Remembers what the last Done or snooze changed, so it can be put right from the alarm's screen.
 * Kept on this phone only.
 */
object Undo {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("undo", Context.MODE_PRIVATE)

    class DoneInfo(val at: Long, val before: Reminder, val nextDue: Long, val completed: Boolean)
    class SnoozeInfo(val at: Long, val mins: Int)

    fun done(ctx: Context, before: Reminder, after: Reminder) {
        prefs(ctx).edit().putString(
            "done_${before.id}",
            JSONObject().put("at", System.currentTimeMillis()).put("before", Store.toJson(before))
                .put("next", after.dueAt).put("completed", after.completed).toString(),
        ).remove("snooze_${before.id}").apply()
    }

    fun snoozed(ctx: Context, id: Long, mins: Int, at: Long = System.currentTimeMillis()) {
        prefs(ctx).edit().putString("snooze_$id", JSONObject().put("at", at).put("mins", mins).toString()).apply()
    }

    /** The last Done, while the alarm is still as that Done left it (and for at most a day). */
    fun lastDone(ctx: Context, r: Reminder): DoneInfo? {
        val o = prefs(ctx).getString("done_${r.id}", null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        val info = runCatching {
            DoneInfo(o.getLong("at"), Store.fromJson(o.getJSONObject("before")), o.getLong("next"), o.getBoolean("completed"))
        }.getOrNull() ?: return null
        val now = System.currentTimeMillis()
        val untouched = r.dueAt == info.nextDue && r.completed == info.completed && r.snoozeUntil == null
        val fresh = now - info.at < 24 * 3600_000L && (r.completed || now < r.dueAt)
        return if (untouched && fresh) info else null
    }

    fun lastSnooze(ctx: Context, r: Reminder): SnoozeInfo? {
        val o = prefs(ctx).getString("snooze_${r.id}", null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        return SnoozeInfo(o.optLong("at"), o.optInt("mins"))
    }

    private fun clear(ctx: Context, id: Long) = prefs(ctx).edit().remove("done_$id").remove("snooze_$id").apply()

    /** Puts it back as it was before Done. Rings at [ringAt], or soon if its time has passed. Returns when it rings. */
    fun undoDone(ctx: Context, info: DoneInfo, ringAt: Long? = null): Long {
        val now = System.currentTimeMillis()
        val b = info.before
        val at = ringAt ?: b.dueAt.takeIf { it > now + 60_000 } ?: (now + 10 * 60_000L)
        val back = b.copy(snoozeUntil = if (at != b.dueAt) at else null, rings = 0, completed = false)
        Store.upsert(back)
        Scheduler.schedule(ctx, back)
        FollowUp.forget(ctx, b.id)
        clear(ctx, b.id)
        Store.logAlarm(b, "Done undone · rings ${fmtWhen(at)}")
        return at
    }

    fun setSnooze(ctx: Context, r: Reminder, until: Long?) {
        val upd = r.copy(snoozeUntil = until, rings = 0)
        Store.upsert(upd)
        Scheduler.schedule(ctx, upd)
        if (until == null) prefs(ctx).edit().remove("snooze_${r.id}").apply()
        Store.logAlarm(r, if (until == null) "Snooze cancelled · rings ${fmtTime(r.dueAt)}" else "Snooze changed · rings ${fmtTime(until)}")
    }
}

private fun pickToday(ctx: Context, done: (Long) -> Unit) {
    val n = LocalTime.now().plusMinutes(30)
    TimePickerDialog(ctx, android.R.style.Theme_Material_Dialog, { _, h, m ->
        var t = LocalDate.now().atTime(h, m)
        if (!t.isAfter(LocalDateTime.now())) t = t.plusDays(1)
        done(fromLdt(t))
    }, n.hour, n.minute, false).show()
}

@Composable
private fun UChip(label: String, selected: Boolean = false, warm: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Text(
        label, fontSize = 12.sp, maxLines = 1,
        color = if (warm || selected) BlueText else TextC,
        modifier = Modifier.clip(shape)
            .then(if (selected) Modifier.background(BlueBg) else Modifier.border(1.dp, if (warm) Color(0xFF4A2A2D) else Color(0xFF2A2A2E), shape))
            .clickable(onClick = onClick).padding(horizontal = 9.dp, vertical = 5.dp),
    )
}

/** Top of an alarm's screen: undo a Done by mistake, or change a snooze. [onUndone] runs after an undo. */
@Composable
fun UndoCard(r: Reminder, onUndone: () -> Unit) {
    val ctx = LocalContext.current
    val now = System.currentTimeMillis()
    val done = Undo.lastDone(ctx, r)
    val snoozing = r.snoozeUntil?.takeIf { it > now && !r.completed }
    if (done == null && snoozing == null) return

    fun undo(at: Long?) {
        val when_ = Undo.undoDone(ctx, done!!, at)
        Toast.makeText(ctx, "Back on · rings ${fmtWhen(when_)}", Toast.LENGTH_SHORT).show()
        onUndone()
    }

    val shape = RoundedCornerShape(16.dp)
    if (done != null) {
        Column(
            Modifier.padding(top = 10.dp).fillMaxWidth().clip(shape).background(BlueBg).padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Outlined.CheckCircle, null, tint = BlueText, modifier = Modifier.size(16.dp))
                Text(
                    (if (r.type == Type.BILL) "Marked paid at " else "Marked done at ") + fmtTime(done.at),
                    color = BlueText, fontSize = 14.sp,
                )
            }
            Text(
                if (done.completed) "Finished, won't ring again" else "Next ring: ${fmtWhen(r.dueAt)}",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 3.dp, bottom = 10.dp),
            )
            Text(
                if (r.type == Type.BILL) "Undo paid" else "Undo done", color = OnAccent, fontSize = 13.sp,
                modifier = Modifier.clip(RoundedCornerShape(12.dp)).background(Blue).clickable { undo(null) }
                    .padding(horizontal = 14.dp, vertical = 6.dp),
            )
            Text("Ring again today", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 12.dp, bottom = 6.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(10 to "In 10 min", 30 to "In 30 min", 60 to "In 1 hr").forEach { (m, l) ->
                    UChip(l, warm = true) { undo(System.currentTimeMillis() + m * 60_000L) }
                }
                UChip("Pick time", warm = true) { pickToday(ctx) { undo(it) } }
            }
        }
    } else if (snoozing != null) {
        val info = Undo.lastSnooze(ctx, r)
        val from = info?.at?.takeIf { it > 0 } ?: now
        fun set(until: Long?) {
            Undo.setSnooze(ctx, r, until)
            Toast.makeText(ctx, if (until == null) "Snooze cancelled" else "Rings ${fmtTime(until)}", Toast.LENGTH_SHORT).show()
        }
        Column(
            Modifier.padding(top = 10.dp).fillMaxWidth().clip(shape).background(CardBg)
                .border(1.dp, Color(0xFF2A2A2E), shape).padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            Text("Snoozed · rings ${fmtTime(snoozing)}", color = TextC, fontSize = 14.sp)
            if (info != null && info.mins > 0) Text(
                "You chose ${if (info.mins < 60) "${info.mins} min" else "${info.mins / 60} hr"} at ${fmtTime(info.at)}",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 3.dp),
            )
            Text("Change to", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp, bottom = 6.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(15 to "15 min", 30 to "30 min", 60 to "1 hr", 120 to "2 hr").forEach { (m, l) ->
                    val target = (from + m * 60_000L).let { if (it <= System.currentTimeMillis()) System.currentTimeMillis() + m * 60_000L else it }
                    UChip(l, selected = info?.mins == m, warm = false) {
                        Undo.snoozed(ctx, r.id, m, from)
                        set(target)
                    }
                }
                UChip("Pick time", warm = false) { pickToday(ctx) { set(it) } }
            }
            Text(
                "Cancel snooze", color = BlueText, fontSize = 13.sp,
                modifier = Modifier.padding(top = 10.dp).clip(RoundedCornerShape(8.dp)).clickable { set(null) }.padding(vertical = 2.dp),
            )
        }
    }
}
