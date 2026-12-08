@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.personal.remindme

import android.Manifest
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/** Four-point sparkle, for "Ask Gemini". */
val SparkleIcon by lazy {
    pathIcon(
        "Sparkle",
        "M11,3C11.6,8.2 14.8,11.4 20,12C14.8,12.6 11.6,15.8 11,21C10.4,15.8 7.2,12.6 2,12C7.2,11.4 10.4,8.2 11,3Z" +
            "M19,1.5C19.25,3.4 20.1,4.25 22,4.5C20.1,4.75 19.25,5.6 19,7.5C18.75,5.6 17.9,4.75 16,4.5C17.9,4.25 18.75,3.4 19,1.5Z",
    )
}

/** A reminder the assistant filled in, handed to the edit screen when you tap Edit. */
object AssistantDraft {
    private var pending: Reminder? = null
    fun put(r: Reminder) { pending = r }
    fun take(): Reminder? = pending.also { pending = null }
}

/**
 * "Add an alarm at 7 pm to check bills": Android's speech-to-text writes down what was said (on the
 * phone, free), then Gemini turns the sentence into a reminder. Nothing is saved until you tap Add.
 * Uses the Google key from Settings → Voice transcripts.
 */
object Assistant {
    val open = MutableStateFlow(false)
    private val MODELS = listOf("gemini-3.1-flash-lite", "gemini-3.5-flash-lite")

    /** Why the last call failed, in plain words (shown to the user). */
    @Volatile var lastError: String = ""

    /** What the assistant understood. [ask] = it needs one more thing (a question to show). */
    data class Draft(
        val heard: String,
        val r: Reminder? = null,
        val with: Person? = null,
        val forP: Person? = null,
        val list: Reminder? = null,
        val items: List<String> = emptyList(),
        val needTime: Boolean = false,
        val ask: String? = null,
    )

    private fun lists() = Store.reminders.value.filter { it.type == Type.ERRAND && (it.items.isNotEmpty() || it.sharedId != null) && !it.isTest }

    private fun prompt(text: String): String {
        val now = LocalDateTime.now()
        val people = Cloud.people.value.joinToString { it.name }.ifBlank { "none" }
        val listNames = lists().joinToString { it.title }.ifBlank { "none" }
        return """You turn a spoken request into a reminder for a family reminders app in India. Now: ${now.toLocalDate()} (${now.dayOfWeek}), ${now.toLocalTime().withNano(0)}.
Connected people: $people. Existing lists: $listNames.
Request: "$text"
Return JSON only:
{"kind": "reminder" | "items" | "unclear",
 "title": "short title, sentence case, no time words",
 "type": "ALARM" (default: a reminder or task with an alarm) | "BILL" (something to pay, like rent or a bill) | "CHECK" (check later, no alarm, a gentle daily note),
 "date": "YYYY-MM-DD" or null, "time": "HH:MM" 24h or null (morning = 09:00, afternoon = 14:00, evening = 18:00, tonight/night = 20:00),
 "repeat": "NONE" | "DAILY" | "WEEKLY" | "MONTHLY" | "YEARLY" | "WEEKDAYS",
 "weekdays": [1-7, Monday = 1] (only for WEEKDAYS, like Mon/Wed/Fri),
 "with": a connected person's name if it is a shared alarm for both of us, else null,
 "for": a connected person's name if they are asked to do it, else null,
 "items": ["..."] things to add to a list (for kind items),
 "list": the existing list's name to add to (for kind items; the shopping list for groceries),
 "question": for unclear only, one short question to ask}
Use kind items only for adding things to an existing list. Never invent a time that was not said or implied."""
    }

    /** Blocking: call off the main thread. */
    private fun gemini(key: String, text: String): JSONObject? {
        val body = JSONObject().put(
            "contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt(text))))),
        ).put("generationConfig", JSONObject().put("temperature", 0).put("responseMimeType", "application/json"))
        for (model in MODELS) for (attempt in 0..1) {
            val c = java.net.URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
                .openConnection() as java.net.HttpURLConnection
            c.requestMethod = "POST"
            c.connectTimeout = 15_000
            c.readTimeout = 40_000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("x-goog-api-key", key)
            val code = try {
                c.outputStream.use { it.write(body.toString().toByteArray()) }
                c.responseCode
            } catch (e: Exception) {
                lastError = "No connection to Gemini (${e.javaClass.simpleName}). Check the internet and try again."
                return null
            }
            if (code == 503 && attempt == 0) {
                Thread.sleep(5_000); continue
            }
            if (code != 200) {
                val msg = runCatching {
                    JSONObject(c.errorStream.bufferedReader().readText()).getJSONObject("error").optString("message")
                }.getOrNull().orEmpty().take(160)
                lastError = "Gemini said no ($code). $msg".trim()
                break // try the next model
            }
            val out = JSONObject(c.inputStream.bufferedReader().readText())
            val parts = out.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
            val txt = (0 until parts.length()).map { parts.getJSONObject(it) }
                .filter { !it.optBoolean("thought") }.joinToString("") { it.optString("text") }
            return JSONObject(txt.substring(txt.indexOf('{'), txt.lastIndexOf('}') + 1))
        }
        return null
    }

    private fun person(name: String?): Person? {
        val n = name?.trim()?.lowercase()?.ifBlank { null } ?: return null
        return Cloud.people.value.find { it.name.lowercase() == n || it.name.lowercase().startsWith(n) || n.startsWith(it.name.lowercase()) }
    }

    /** Turns Gemini's answer into a draft. */
    private fun draftOf(heard: String, j: JSONObject): Draft {
        val kind = j.optString("kind")
        if (kind == "items") {
            val items = (0 until (j.optJSONArray("items")?.length() ?: 0)).map { j.getJSONArray("items").getString(it).trim() }.filter { it.isNotEmpty() }
            val want = j.optString("list").lowercase()
            val all = lists()
            val list = all.find { it.title.lowercase() == want } ?: all.find { want.isNotBlank() && (want in it.title.lowercase() || it.title.lowercase() in want) }
                ?: all.find { "shop" in it.title.lowercase() } ?: all.firstOrNull()
            if (items.isEmpty()) return Draft(heard, ask = "What should I add?")
            if (list == null) return Draft(heard, ask = "Which list? You don't have one yet. Tap + to make it first.")
            return Draft(heard, list = list, items = items)
        }
        if (kind != "reminder") return Draft(heard, ask = j.optString("question").ifBlank { "Sorry, what should I add?" })
        val title = j.optString("title").trim().ifBlank { return Draft(heard, ask = "What should the reminder say?") }
        val type = when (j.optString("type")) { "BILL" -> Type.BILL; "CHECK" -> Type.CHECK; else -> Type.ERRAND }
        val repeat = runCatching { Repeat.valueOf(j.optString("repeat", "NONE")) }.getOrDefault(Repeat.NONE)
        val date = j.optString("date").takeIf { it.length == 10 }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val time = j.optString("time").takeIf { it.length >= 4 }?.let { runCatching { LocalTime.parse(it.padStart(5, '0')) }.getOrNull() }
        val mask = (0 until (j.optJSONArray("weekdays")?.length() ?: 0)).sumOf { 1 shl (j.getJSONArray("weekdays").getInt(it) - 1) }
        val with = person(j.optString("with").takeIf { !j.isNull("with") })
        val forP = person(j.optString("for").takeIf { !j.isNull("for") })
        if (type == Type.CHECK) {
            val r = Reminder(
                id = Store.newId(), type = Type.CHECK, title = title, repeat = if (repeat in listOf(Repeat.WEEKLY, Repeat.MONTHLY)) repeat else Repeat.DAILY,
                dueAt = date?.let { fromLdt(it.atStartOfDay()) } ?: 0L,
            )
            return Draft(heard, r = r)
        }
        val base = Reminder(id = Store.newId(), type = type, title = title, repeat = if (repeat == Repeat.WEEKDAYS && mask == 0) Repeat.WEEKLY else repeat, weekMask = mask)
        if (time == null && forP == null) return Draft(heard, r = base.copy(dueAt = fromLdt((date ?: LocalDate.now()).atTime(9, 0))), with = with, needTime = true)
        return Draft(heard, r = withTime(base, date, time ?: LocalTime.of(9, 0)), with = with, forP = forP)
    }

    /** Sets the first time it rings: the date given (or today, or tomorrow if that time has passed). */
    fun withTime(r: Reminder, date: LocalDate?, time: LocalTime): Reminder {
        var d = (date ?: LocalDate.now()).atTime(time)
        if (date == null && !d.isAfter(LocalDateTime.now())) d = d.plusDays(1)
        val rule = r.copy(
            anchorDay = d.dayOfMonth, weekday = d.dayOfWeek.value,
            weekMask = if (r.repeat == Repeat.WEEKDAYS) r.weekMask else 1 shl (d.dayOfWeek.value - 1),
        )
        var first = Rules.firstOnOrAfter(rule, d)
        var g = 0
        while (!first.isAfter(LocalDateTime.now()) && rule.repeat != Repeat.NONE && g++ < 2000) first = Rules.step(rule, first)
        return rule.copy(dueAt = fromLdt(first))
    }

    /** Ask Gemini. [done] runs on the main thread. */
    fun understand(ctx: Context, heard: String, done: (Draft?) -> Unit) {
        val key = Transcriber.key(ctx)
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        Thread {
            lastError = ""
            val d = runCatching { gemini(key, heard)?.let { draftOf(heard, it) } }
                .onFailure { lastError = "Couldn't read Gemini's answer (${it.javaClass.simpleName}: ${it.message?.take(80)})" }
                .getOrNull()
            main.post { done(d) }
        }.start()
    }

    /** Saves what was confirmed. Returns the message to show. */
    fun save(ctx: Context, d: Draft): String {
        if (d.list != null) {
            val cur = Store.get(d.list.id) ?: d.list
            val have = cur.items.filter { !it.done }.map { it.name.lowercase() }.toSet()
            val add = d.items.filter { it.lowercase() !in have }.distinctBy { it.lowercase() }
                .map { Item(it, by = Store.userName, byUid = Cloud.uid) }
            add.forEach { Store.rememberItem(it.name) }
            val kept = cur.items.filter { o -> add.none { it.name.equals(o.name, true) } }
            Store.upsert(cur.copy(items = add + kept))
            return if (add.isEmpty()) "Already on ${cur.title}" else "Added ${add.size} to ${cur.title}"
        }
        val r = d.r ?: return "Nothing to add"
        return when {
            d.forP != null -> {
                val due = toLdt(if (r.dueAt > 0) r.dueAt else System.currentTimeMillis()).toLocalDate()
                Cloud.assign(r.copy(dueBy = due.toEpochDay()), d.forP) { err -> if (err != null) Toast.makeText(ctx, err, Toast.LENGTH_LONG).show() }
                "Sent to ${d.forP.name} to accept"
            }
            d.with != null -> {
                Cloud.assignBoth(r, d.with) { err -> if (err != null) Toast.makeText(ctx, err, Toast.LENGTH_LONG).show() }
                "Set. Sent to ${d.with.name} to accept"
            }
            else -> {
                Store.upsert(r)
                Scheduler.schedule(ctx, r)
                if (r.type == Type.CHECK) "Added to check later" else "Added · rings ${fmtWhen(r.dueAt)}"
            }
        }
    }
}

private enum class Stage { IDLE, LISTENING, THINKING, CONFIRM, ASK, NO_KEY }

@Composable
fun AssistantSheet(open: (Screen) -> Unit) {
    val showing by Assistant.open.collectAsState()
    if (!showing) return
    val ctx = LocalContext.current
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var stage by remember { mutableStateOf(if (Transcriber.key(ctx).isBlank()) Stage.NO_KEY else Stage.IDLE) }
    var heard by remember { mutableStateOf("") }
    var typed by remember { mutableStateOf("") }
    var typing by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf<Assistant.Draft?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    val close = { Assistant.open.value = false }

    fun think(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        heard = t
        stage = Stage.THINKING
        Assistant.understand(ctx, t) { d ->
            when {
                d == null -> { note = Assistant.lastError.ifBlank { "Couldn't reach Gemini. Check the internet and try again." }; stage = Stage.IDLE }
                d.ask != null || d.needTime -> { draft = d; stage = Stage.ASK }
                else -> { draft = d; stage = Stage.CONFIRM }
            }
        }
    }

    val sr = remember { if (SpeechRecognizer.isRecognitionAvailable(ctx)) SpeechRecognizer.createSpeechRecognizer(ctx) else null }
    DisposableEffect(Unit) { onDispose { runCatching { sr?.destroy() } } }

    fun listen() {
        if (sr == null) { typing = true; note = "Speech isn't available on this phone. Type instead."; return }
        note = null
        heard = ""
        val prior = if (stage == Stage.ASK) draft?.heard else null
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(t: Int, p: Bundle?) {}
            override fun onPartialResults(p: Bundle?) {
                p?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { heard = it }
            }
            override fun onResults(p: Bundle?) {
                val said = p?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                if (said.isBlank()) { note = "Didn't catch that. Try again."; stage = Stage.IDLE; return }
                think(if (prior != null) "$prior. $said" else said)
            }
            override fun onError(e: Int) {
                note = "Didn't catch that. Try again, or type it."
                stage = Stage.IDLE
            }
        })
        stage = Stage.LISTENING
        sr.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true),
        )
    }

    val mic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) listen() else { typing = true; note = "Allow the microphone to speak, or type it." }
    }
    fun startListening() {
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) listen()
        else mic.launch(Manifest.permission.RECORD_AUDIO)
    }
    // Opens listening straight away.
    LaunchedEffect(Unit) { if (stage == Stage.IDLE) startListening() }

    ModalBottomSheet(onDismissRequest = { runCatching { sr?.cancel() }; close() }, sheetState = state, containerColor = SheetBg) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(start = 20.dp, end = 20.dp, bottom = 20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(SparkleIcon, null, tint = Blue, modifier = Modifier.size(20.dp))
                Text(
                    if (stage == Stage.CONFIRM) "  Add this?" else if (stage == Stage.ASK) "  One more thing" else "  What should I add?",
                    color = TextC, fontSize = 18.sp,
                )
            }
            Spacer(Modifier.height(14.dp))
            when (stage) {
                Stage.NO_KEY -> {
                    Text(
                        "Tell Gemini what to add, like \"alarm at 7 pm to check bills\". It needs a free Google key first: Settings → Voice transcripts.",
                        color = Muted, fontSize = 14.sp,
                    )
                    Spacer(Modifier.height(14.dp))
                    BigButton("Open Settings", Blue, OnAccent) { close(); open(Screen.Settings) }
                }
                Stage.LISTENING, Stage.IDLE, Stage.THINKING -> {
                    if (stage == Stage.LISTENING) Row(
                        Modifier.clip(RoundedCornerShape(12.dp)).clickable { runCatching { sr?.stopListening() } }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(10.dp).clip(CircleShape).background(Red))
                        Text("  Listening… tap to stop", color = Muted, fontSize = 13.sp)
                    }
                    if (stage == Stage.THINKING) Text("Working it out…", color = Muted, fontSize = 13.sp)
                    if (heard.isNotBlank()) Text("“$heard”", color = TextC, fontSize = 17.sp, modifier = Modifier.padding(top = 10.dp))
                    note?.let { Text(it, color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp)) }
                    if (stage != Stage.THINKING) {
                        Text("Try saying", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 14.dp, bottom = 6.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("Alarm at 7 pm to check bills", "Pay rent on the 1st every month", "Add milk and eggs to shopping")
                                .forEach { ex -> Pill(ex, false) { think(ex) } }
                        }
                        Spacer(Modifier.height(12.dp))
                        if (typing) TypeBox(typed, { typed = it }) { think(typed); typed = ""; typing = false }
                        else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SoftButton("Type instead", CardBg, TextC, Modifier.weight(1f), height = 46) { runCatching { sr?.cancel() }; typing = true; stage = Stage.IDLE }
                            if (stage == Stage.IDLE) SoftButton("Speak", BlueBg, BlueText, Modifier.weight(1f), height = 46) { startListening() }
                        }
                    }
                }
                Stage.ASK -> {
                    val d = draft!!
                    Text("You said", color = Muted, fontSize = 12.sp)
                    Text("“${d.heard}”", color = Color(0xFFB8B8BE), fontSize = 15.sp, modifier = Modifier.padding(bottom = 12.dp))
                    if (d.needTime && d.r != null) {
                        Text("When should I remind you?", color = TextC, fontSize = 16.sp, modifier = Modifier.padding(bottom = 10.dp))
                        val now = LocalDateTime.now()
                        val day = toLdt(d.r.dueAt).toLocalDate()
                        val explicit = day != LocalDate.now()
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            fun pick(dt: LocalDate?, t: LocalTime) { draft = d.copy(r = Assistant.withTime(d.r, dt, t), needTime = false); stage = Stage.CONFIRM }
                            if (!explicit) Pill("In 1 hour", false) { val t = now.plusHours(1); pick(t.toLocalDate(), t.toLocalTime().withSecond(0).withNano(0)) }
                            Pill(if (explicit) "9 am" else "Tonight 8 pm", false) { if (explicit) pick(day, LocalTime.of(9, 0)) else pick(null, LocalTime.of(20, 0)) }
                            if (!explicit) Pill("Tomorrow 9 am", false) { pick(LocalDate.now().plusDays(1), LocalTime.of(9, 0)) }
                            Pill("Pick time…", false) {
                                TimePickerDialog(ctx, android.R.style.Theme_Material_Dialog, { _, h, m -> pick(if (explicit) day else null, LocalTime.of(h, m)) }, 9, 0, false).show()
                            }
                        }
                    } else {
                        Text(d.ask ?: "", color = TextC, fontSize = 16.sp)
                    }
                    Spacer(Modifier.height(12.dp))
                    if (typing) TypeBox(typed, { typed = it }) { think("${d.heard}. $typed"); typed = ""; typing = false }
                    else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SoftButton("Type", CardBg, TextC, Modifier.weight(1f), height = 46) { typing = true }
                        SoftButton("Say it", BlueBg, BlueText, Modifier.weight(1f), height = 46) { startListening() }
                    }
                }
                Stage.CONFIRM -> {
                    val d = draft!!
                    Text("You said", color = Muted, fontSize = 12.sp)
                    Text("“${d.heard}”", color = Color(0xFFB8B8BE), fontSize = 15.sp, modifier = Modifier.padding(bottom = 12.dp))
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(CardBg).padding(horizontal = 14.dp, vertical = 6.dp)) {
                        if (d.list != null) {
                            InfoLine("Add to", d.list.title)
                            InfoLine("Items", d.items.joinToString(", "))
                        } else d.r?.let { r ->
                            InfoLine("What", r.title)
                            InfoLine(
                                "When",
                                when {
                                    r.type == Type.CHECK -> if (r.dueAt > 0) "By ${fmtDate(toLdt(r.dueAt).toLocalDate())}" else "No date"
                                    d.forP != null -> "Due ${fmtDate(toLdt(r.dueAt).toLocalDate())}"
                                    else -> fmtWhen(r.dueAt)
                                },
                            )
                            InfoLine("Repeat", if (r.type == Type.CHECK) "Reminds ${r.repeat.name.lowercase()}" else repeatShort(r))
                            InfoLine(
                                "Type",
                                when {
                                    d.forP != null -> "Errand for ${d.forP.name}"
                                    d.with != null -> "Shared alarm · you + ${d.with.name}"
                                    r.type == Type.BILL -> "Bill"
                                    r.type == Type.CHECK -> "Check later"
                                    else -> "Alarm · just you"
                                },
                                last = true,
                            )
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (d.list == null && d.r != null) SoftButton("Edit", CardBg, TextC, Modifier.weight(1f), height = 48) {
                            AssistantDraft.put(d.r); close(); open(Screen.Edit(null))
                        }
                        SoftButton("Add", Blue, OnAccent, Modifier.weight(1f), height = 48) {
                            val msg = Assistant.save(ctx, d)
                            Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
                            close()
                        }
                    }
                    Text(
                        "Not right? Speak again", color = BlueText, fontSize = 13.sp,
                        modifier = Modifier.padding(top = 12.dp).clip(RoundedCornerShape(10.dp)).clickable { draft = null; startListening() }.padding(6.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun InfoLine(label: String, value: String, last: Boolean = false) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.Top) {
        Text(label, color = Muted, fontSize = 13.sp, modifier = Modifier.padding(end = 12.dp))
        Text(value, color = TextC, fontSize = 14.sp, modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.End)
    }
    if (!last) Box(Modifier.fillMaxWidth().height(1.dp).background(Line))
}

@Composable
private fun TypeBox(value: String, onChange: (String) -> Unit, send: () -> Unit) {
    OutlinedTextField(
        value = value, onValueChange = onChange, modifier = Modifier.fillMaxWidth(), singleLine = true,
        shape = FieldShape, colors = fieldColors(), placeholder = { Text("Alarm at 7 pm to check bills") },
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Send),
        keyboardActions = KeyboardActions(onSend = { send() }),
    )
}
