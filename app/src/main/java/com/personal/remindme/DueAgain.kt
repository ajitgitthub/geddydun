package com.personal.remindme

import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * "Due again" suggestions for a list, worked out on the phone from what was ticked before.
 *
 * Shared lists: every tick is in the list's cloud log ("got Milk"). Lists on this phone only:
 * ticks are in History ("Shopping · ticked by you"). An item bought on 3 or more separate trips,
 * at a fairly steady gap, is suggested once that gap has passed since the last time.
 */
object DueAgain {
    data class Due(val name: String, val gapDays: Int)

    private const val DAY = 24 * 60 * 60 * 1000L
    private const val TRIP = 12 * 60 * 60 * 1000L

    /** Full tick history of shared lists, read once per app start. */
    private val fetched = MutableStateFlow<Map<String, List<LogEntry>>>(emptyMap())
    private val asked = mutableSetOf<String>()

    private fun fetch(listId: String) {
        if (!asked.add(listId)) return
        FirebaseFirestore.getInstance().collection("lists").document(listId).collection("log").get()
            .addOnSuccessListener { snap ->
                val all = snap.documents.map {
                    LogEntry(it.getString("who") ?: "", it.getString("uid") ?: "", it.getString("text") ?: "", it.getLong("ts") ?: 0L)
                }
                fetched.value = fetched.value + (listId to all)
            }
            .addOnFailureListener { asked.remove(listId) }
    }

    /** Ticks for this list, oldest first: (time, item name, true = got / false = unticked). */
    private fun ticks(r: Reminder): List<Triple<Long, String, Boolean>> {
        val id = r.sharedId
        if (id != null) {
            fetch(id)
            val entries = ((fetched.value[id] ?: emptyList()) + (Cloud.logs.value[id] ?: emptyList()))
                .distinctBy { Triple(it.ts, it.uid, it.text) }
            return entries.mapNotNull {
                when {
                    it.text.startsWith("got ") -> Triple(it.ts, it.text.removePrefix("got "), true)
                    it.text.startsWith("unticked ") -> Triple(it.ts, it.text.removePrefix("unticked "), false)
                    else -> null
                }
            }.sortedBy { it.first }
        }
        val mark = "${r.title} · ticked by you"
        return Store.events.value.filter { it.text == mark }.map { Triple(it.ts, it.title, true) }.sortedBy { it.first }
    }

    fun norm(name: String): String {
        val n = name.trim().lowercase().replace(Regex("\\s+"), " ")
        return if (n.length > 3 && n.endsWith("s") && !n.endsWith("ss")) n.dropLast(1) else n
    }

    /** Items probably due again on this list, most overdue first. [onList] = names already waiting. */
    fun forList(r: Reminder, onList: Collection<String>, now: Long = System.currentTimeMillis()): List<Due> {
        val buys = mutableMapOf<String, MutableList<Pair<Long, String>>>()
        for ((ts, name, got) in ticks(r)) {
            val k = norm(name)
            if (k.isEmpty()) continue
            val l = buys.getOrPut(k) { mutableListOf() }
            if (got) l += ts to name.trim()
            else if (l.isNotEmpty() && ts - l.last().first < DAY) l.removeAt(l.lastIndex) // ticked by mistake
        }
        val waiting = onList.map { norm(it) }.toSet()
        return buys.filterKeys { it !in waiting }.mapNotNull { (_, l) ->
            // One trip = ticks within 12 hours of each other.
            val trips = mutableListOf<Long>()
            l.map { it.first }.sorted().forEach { if (trips.isEmpty() || it - trips.last() > TRIP) trips += it }
            if (trips.size < 3) return@mapNotNull null
            val gaps = trips.zipWithNext { a, b -> (b - a).toDouble() / DAY }.sorted()
            val gap = gaps[gaps.size / 2]
            if (gap < 1.0 || gap > 60.0) return@mapNotNull null
            val since = (now - trips.last()).toDouble() / DAY
            if (since < gap * 0.9 || since > gap * 3 + 2) return@mapNotNull null
            Due(l.last().second, gap.toInt().coerceAtLeast(1)) to since / gap
        }.sortedByDescending { it.second }.map { it.first }.take(10)
    }

    /** Recompose when the cloud history arrives. */
    val updates get() = fetched
}
