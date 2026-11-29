package com.personal.remindme

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.json.JSONObject
import java.time.LocalDate

/**
 * "Did you really do it?" For alarms with the switch on: 2 hours after Done, a quiet notification
 * asks Yes, done / Not yet. Not yet brings the alarm back at the same time tomorrow (a repeating
 * alarm keeps its next date). Ignored, it asks once more at 8 pm, then lets it go.
 */
object FollowUp {
    private const val ASK = "com.personal.remindme.FOLLOWUP_ASK"
    const val YES = "com.personal.remindme.FOLLOWUP_YES"
    const val NOT_YET = "com.personal.remindme.FOLLOWUP_NOT_YET"
    private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("followups", Context.MODE_PRIVATE)

    /** What's waiting for an answer: time it was due before Done, when to ask next (0 = no more asks). */
    private data class Wait(val prevDue: Long, val askAt: Long, val stage: Int, val doneAt: Long)

    private fun read(ctx: Context, id: Long): Wait? = prefs(ctx).getString(id.toString(), null)?.let {
        runCatching {
            val o = JSONObject(it)
            Wait(o.getLong("prev"), o.getLong("at"), o.getInt("stage"), o.getLong("done"))
        }.getOrNull()
    }

    private fun write(ctx: Context, id: Long, w: Wait) = prefs(ctx).edit().putString(
        id.toString(), JSONObject().put("prev", w.prevDue).put("at", w.askAt).put("stage", w.stage).put("done", w.doneAt).toString(),
    ).apply()

    private fun forget(ctx: Context, id: Long) {
        prefs(ctx).edit().remove(id.toString()).apply()
        ctx.getSystemService(AlarmManager::class.java).cancel(askPi(ctx, id))
        NotificationManagerCompat.from(ctx).cancel(key(id))
    }

    private fun key(id: Long) = ("followup_$id").hashCode()

    private fun askPi(ctx: Context, id: Long) = PendingIntent.getBroadcast(
        ctx, key(id), Intent(ctx, FollowUpReceiver::class.java).setAction("$ASK.$id").putExtra("id", id), FLAGS,
    )

    private fun actionPi(ctx: Context, id: Long, action: String, code: Int) = PendingIntent.getBroadcast(
        ctx, key(id) * 31 + code, Intent(ctx, FollowUpReceiver::class.java).setAction("$action.$id").putExtra("id", id), FLAGS,
    )

    /** Not at night: anything after 10 pm or before 8 am waits for 9 am. */
    private fun daytime(t: Long): Long {
        val d = toLdt(t)
        return when {
            d.hour >= 22 -> fromLdt(d.toLocalDate().plusDays(1).atTime(9, 0))
            d.hour < 8 -> fromLdt(d.toLocalDate().atTime(9, 0))
            else -> t
        }
    }

    private fun schedule(ctx: Context, id: Long, at: Long) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val t = maxOf(at, System.currentTimeMillis() + 1000)
        if (am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, askPi(ctx, id))
        else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, askPi(ctx, id))
    }

    /** Called when an alarm is marked done. [r] is how it was before it moved on. */
    fun onDone(ctx: Context, r: Reminder) {
        if (!r.askAfter || r.isTest) return
        val now = System.currentTimeMillis()
        val at = daytime(now + 2 * 60 * 60 * 1000L)
        write(ctx, r.id, Wait(r.dueAt, at, 1, now))
        schedule(ctx, r.id, at)
    }

    /** After a reboot, alarms are gone: set the waiting questions again. */
    fun rescheduleAll(ctx: Context) {
        prefs(ctx).all.keys.mapNotNull { it.toLongOrNull() }.forEach { id ->
            val w = read(ctx, id) ?: return@forEach
            if (w.askAt > 0) schedule(ctx, id, w.askAt)
        }
    }

    @SuppressLint("MissingPermission")
    fun ask(ctx: Context, id: Long) {
        val w = read(ctx, id) ?: return
        val r = Store.get(id)
        if (r == null || !r.askAfter) return forget(ctx, id)
        // Once more at 8 pm the same day, if that's still ahead; after that it's let go.
        val evening = fromLdt(LocalDate.now().atTime(20, 0))
        val again = w.stage == 1 && System.currentTimeMillis() < evening - 30 * 60 * 1000L
        write(ctx, id, w.copy(askAt = if (again) evening else 0L, stage = w.stage + 1))
        if (again) schedule(ctx, id, evening)
        if (!Perms.notifications(ctx)) return
        val open = PendingIntent.getActivity(
            ctx, key(id),
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            FLAGS,
        )
        val question = if (r.type == Type.BILL) "Did you pay ${r.title}?" else "Did you really do it? ${r.title}"
        val n = NotificationCompat.Builder(ctx, Notifs.QUIET)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(question)
            .setContentText("You tapped Done at ${fmtTime(w.doneAt)}")
            .setContentIntent(open)
            .setAutoCancel(true)
            .addAction(0, if (r.type == Type.BILL) "Yes, paid" else "Yes, done", actionPi(ctx, id, YES, 1))
            .addAction(0, "Not yet", actionPi(ctx, id, NOT_YET, 2))
            .build()
        try {
            NotificationManagerCompat.from(ctx).notify(key(id), n)
        } catch (_: SecurityException) {
        }
    }

    fun yes(ctx: Context, id: Long) {
        forget(ctx, id)
        Store.get(id)?.let { Store.logAlarm(it, "Checked: it's done") }
    }

    /** Not done after all: back on the list, ringing at the same time tomorrow. */
    fun notYet(ctx: Context, id: Long) {
        val w = read(ctx, id)
        forget(ctx, id)
        val r = Store.get(id) ?: return
        val prev = w?.prevDue?.takeIf { it > 0 } ?: r.dueAt
        val tomorrow = fromLdt(LocalDate.now().plusDays(1).atTime(toLdt(prev).toLocalTime()))
        val back = r.copy(
            dueAt = prev, completed = false, snoozeUntil = tomorrow, rings = 0,
            history = if (r.type == Type.BILL) r.history.filterIndexed { i, p -> !(i == 0 && p.dueAt == prev) } else r.history,
        )
        Store.upsert(back)
        Scheduler.schedule(ctx, back)
        Store.logAlarm(r, "Not done yet · rings again ${fmtWhen(tomorrow)}")
        Notifs.note(ctx, "followup_note_$id", "${r.title} rings again tomorrow", "At ${fmtTime(tomorrow)}. Next time it's done, tap Done again.")
    }
}

class FollowUpReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val id = intent.getLongExtra("id", -1)
        if (id < 0) return
        val action = intent.action ?: return
        when {
            action.startsWith(FollowUp.YES) -> FollowUp.yes(ctx, id)
            action.startsWith(FollowUp.NOT_YET) -> FollowUp.notYet(ctx, id)
            else -> FollowUp.ask(ctx, id)
        }
    }
}
