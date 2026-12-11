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

/** Top of an alarm's screen: undo a Done by mistake, or change a snooze. [onUndone] runs after an undo. */
@Composable
fun UndoCard(r: Reminder, onUndone: () -> Unit) {
    val ctx = LocalContext.current
    val now = System.currentTimeMillis()
    val done = Undo.lastDone(ctx, r)
    val snoozing = r.snoozeUntil?.takeIf { it > now && !r.completed }
    if (done == null && snoozing == null) return

    fun undo(at: Long?) {
        val whenAt = Undo.undoDone(ctx, done!!, at)
        Toast.makeText(ctx, "Back on · rings ${fmtWhen(whenAt)}", Toast.LENGTH_SHORT).show()
        onUndone()
    }

    Column(Modifier.padding(bottom = 8.dp)) {
        if (done != null) {
            Caps(
                (if (r.type == Type.BILL) "Paid at " else "Done at ") + fmtTime(done.at) +
                    if (done.completed) " · won't ring again" else " · next ${fmtWhen(r.dueAt)}",
                Modifier.padding(top = 0.dp),
            )
            Pill(if (r.type == Type.BILL) "Undo paid" else "Undo done", true) { undo(null) }
            Caps("Or ring again today")
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(10 to "In 10 min", 30 to "In 30 min", 60 to "In 1 hr").forEach { (m, l) ->
                    Pill(l, false) { undo(System.currentTimeMillis() + m * 60_000L) }
                }
                Pill("Pick time", false) { pickToday(ctx) { undo(it) } }
            }
        } else if (snoozing != null) {
            val info = Undo.lastSnooze(ctx, r)
            val from = info?.at?.takeIf { it > 0 } ?: now
            fun set(until: Long?) {
                Undo.setSnooze(ctx, r, until)
                Toast.makeText(ctx, if (until == null) "Snooze cancelled" else "Rings ${fmtTime(until)}", Toast.LENGTH_SHORT).show()
            }
            Caps("Snoozed · rings ${fmtTime(snoozing)}", Modifier.padding(top = 0.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(15 to "15 min", 30 to "30 min", 60 to "1 hr", 120 to "2 hr").forEach { (m, l) ->
                    Pill(l, info?.mins == m) {
                        val target = (from + m * 60_000L).let { if (it <= System.currentTimeMillis()) System.currentTimeMillis() + m * 60_000L else it }
                        Undo.snoozed(ctx, r.id, m, from)
                        set(target)
                    }
                }
                Pill("Pick time", false) { pickToday(ctx) { set(it) } }
            }
            Text(
                "Cancel snooze", color = BlueText, fontSize = 14.sp,
                modifier = Modifier.padding(top = 8.dp).clip(RoundedCornerShape(50)).background(CardBg)
                    .clickable { set(null) }.padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }
    }
}
