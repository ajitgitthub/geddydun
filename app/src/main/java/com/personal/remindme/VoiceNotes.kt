package com.personal.remindme

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.firebase.firestore.Blob
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A voice clip on a note. The sound itself is a small .m4a file (and, for shared notes, a cloud copy). */
data class Clip(val id: String, val by: String, val dur: Long, val ts: Long, val text: String = "")

/**
 * Where clips live:
 *  - on this phone: files/voice/{clipId}.m4a (recordings, and downloaded copies of shared ones)
 *  - shared notes: notes/{noteId}/clips/{clipId}  data (bytes), by, ts — about 180 KB a minute
 */
object VoiceClips {
    const val MAX_MS = 3 * 60 * 1000L
    private val db by lazy { FirebaseFirestore.getInstance() }

    fun dir(ctx: Context) = File(ctx.filesDir, "voice").apply { mkdirs() }
    fun file(ctx: Context, id: String) = File(dir(ctx), "$id.m4a")

    fun toJson(list: List<Clip>) = JSONArray().apply {
        list.forEach { put(JSONObject().put("id", it.id).put("by", it.by).put("dur", it.dur).put("ts", it.ts).put("text", it.text)) }
    }

    fun fromJson(a: JSONArray?): List<Clip> = if (a == null) emptyList() else (0 until a.length()).map {
        val o = a.getJSONObject(it)
        Clip(o.getString("id"), o.optString("by"), o.optLong("dur"), o.optLong("ts"), o.optString("text"))
    }

    fun toMaps(list: List<Clip>) = list.map { mapOf("id" to it.id, "by" to it.by, "dur" to it.dur, "ts" to it.ts, "text" to it.text) }

    @Suppress("UNCHECKED_CAST")
    fun fromMaps(v: Any?): List<Clip> = (v as? List<Map<String, Any?>>)?.mapNotNull {
        val id = it["id"] as? String ?: return@mapNotNull null
        Clip(
            id, it["by"] as? String ?: "", (it["dur"] as? Number)?.toLong() ?: 0L, (it["ts"] as? Number)?.toLong() ?: 0L,
            it["text"] as? String ?: "",
        )
    } ?: emptyList()

    private fun clips(noteId: String) = db.collection("notes").document(noteId).collection("clips")

    /** Shared note saved: send up new clips, remove deleted ones. */
    fun syncShared(ctx: Context, noteId: String, before: List<Clip>, after: List<Clip>) {
        val had = before.map { it.id }.toSet()
        after.filter { it.id !in had }.forEach { c ->
            val f = file(ctx, c.id)
            if (f.exists()) clips(noteId).document(c.id).set(
                mapOf("data" to Blob.fromBytes(f.readBytes()), "by" to c.by, "ts" to c.ts),
            )
        }
        val keep = after.map { it.id }.toSet()
        before.filter { it.id !in keep }.forEach { clips(noteId).document(it.id).delete(); file(ctx, it.id).delete() }
    }

    /** Note deleted (or made private): its cloud clips go. */
    fun dropShared(noteId: String, list: List<Clip>) = list.forEach { clips(noteId).document(it.id).delete() }

    fun dropLocal(ctx: Context, list: List<Clip>) = list.forEach { file(ctx, it.id).delete() }

    /** Makes sure the clip is on this phone, downloading a shared one if needed. */
    fun fetch(ctx: Context, noteId: String, shared: Boolean, c: Clip, done: (File?) -> Unit) {
        val f = file(ctx, c.id)
        if (f.exists() && f.length() > 0) return done(f)
        if (!shared) return done(null)
        clips(noteId).document(c.id).get()
            .addOnSuccessListener { d ->
                val b = d.getBlob("data")
                if (b == null) done(null) else {
                    f.writeBytes(b.toBytes()); done(f)
                }
            }
            .addOnFailureListener { done(null) }
    }
}

/** One recorder for the whole app. */
object Recorder {
    val recording = MutableStateFlow<String?>(null) // clip id being recorded
    private var rec: MediaRecorder? = null
    private var started = 0L

    fun start(ctx: Context, onAutoStop: () -> Unit): Boolean {
        stopQuietly()
        val id = Notes.newId()
        return try {
            val r = MediaRecorder(ctx).apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioChannels(1)
                setAudioSamplingRate(22050)
                setAudioEncodingBitRate(24000)
                setMaxDuration(VoiceClips.MAX_MS.toInt())
                setOutputFile(VoiceClips.file(ctx, id).absolutePath)
                setOnInfoListener { _, what, _ -> if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) onAutoStop() }
                prepare()
                start()
            }
            rec = r
            started = System.currentTimeMillis()
            recording.value = id
            true
        } catch (_: Exception) {
            stopQuietly()
            false
        }
    }

    fun elapsed(): Long = if (recording.value != null) System.currentTimeMillis() - started else 0L

    /** Stops and returns the new clip, or null if it was too short or failed. */
    fun stop(ctx: Context): Clip? {
        val id = recording.value ?: return null
        val dur = (System.currentTimeMillis() - started).coerceAtMost(VoiceClips.MAX_MS)
        val ok = runCatching { rec?.stop() }.isSuccess
        runCatching { rec?.release() }
        rec = null
        recording.value = null
        val f = VoiceClips.file(ctx, id)
        if (!ok || dur < 700 || !f.exists()) {
            f.delete(); return null
        }
        return Clip(id, Store.userName.ifBlank { "Me" }, dur, System.currentTimeMillis())
    }

    private fun stopQuietly() {
        runCatching { rec?.stop() }
        runCatching { rec?.release() }
        rec = null
        recording.value = null
    }
}

/** One player for the whole app. */
object Player {
    val playing = MutableStateFlow<String?>(null)
    private var mp: MediaPlayer? = null

    fun toggle(ctx: Context, noteId: String, shared: Boolean, c: Clip) {
        if (playing.value == c.id) return stop()
        stop()
        playing.value = c.id
        VoiceClips.fetch(ctx, noteId, shared, c) { f ->
            if (playing.value != c.id) return@fetch
            if (f == null) {
                playing.value = null
                Toast.makeText(ctx, "Couldn't load this voice note", Toast.LENGTH_SHORT).show()
                return@fetch
            }
            try {
                mp = MediaPlayer().apply {
                    setDataSource(f.absolutePath)
                    setOnCompletionListener { stop() }
                    prepare()
                    start()
                }
            } catch (_: Exception) {
                stop()
            }
        }
    }

    fun position(): Long = runCatching { mp?.currentPosition?.toLong() ?: 0L }.getOrDefault(0L)

    fun stop() {
        runCatching { mp?.stop() }
        runCatching { mp?.release() }
        mp = null
        playing.value = null
    }
}

fun durText(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
}

/** Little bars that look like a recording (drawn from the clip id, not the sound). */
@Composable
private fun Wave(id: String, progress: Float, modifier: Modifier = Modifier) {
    val h = remember(id) { val r = java.util.Random(id.hashCode().toLong()); List(22) { 5 + r.nextInt(15) } }
    Row(modifier.height(22.dp), horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
        h.forEachIndexed { i, v ->
            Box(
                Modifier.width(3.dp).height(v.dp).clip(RoundedCornerShape(2.dp))
                    .background(if (i < progress * h.size) Blue else Color(0xFF5A5A60)),
            )
        }
    }
}

@Composable
fun ClipRow(
    noteId: String, shared: Boolean, c: Clip, showBy: Boolean,
    onText: ((String) -> Unit)? = null, onDelete: (() -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val playing by Player.playing.collectAsState()
    val on = playing == c.id
    var pos by remember { mutableLongStateOf(0L) }
    LaunchedEffect(on) {
        pos = 0L
        while (on) {
            pos = Player.position(); delay(200)
        }
    }
    val working by Transcriber.working.collectAsState()
    Column(Modifier.padding(top = 6.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(CardBg)) {
    Row(
        Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier.size(32.dp).clip(CircleShape).background(Blue).clickable { Player.toggle(ctx, noteId, shared, c) },
            contentAlignment = Alignment.Center,
        ) {
            if (on) Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                repeat(2) { Box(Modifier.width(3.dp).height(12.dp).background(OnAccent)) }
            } else Icon(Icons.Outlined.PlayArrow, "Play voice note", tint = OnAccent, modifier = Modifier.size(20.dp))
        }
        Wave(c.id, if (on && c.dur > 0) pos.toFloat() / c.dur else 0f, Modifier.weight(1f))
        Text(
            (if (on) durText(pos) + " / " else "") + durText(c.dur) + if (showBy && c.by.isNotBlank()) " · ${c.by}" else "",
            color = Muted, fontSize = 12.sp,
        )
        if (onDelete != null) IconButton(onClick = { if (on) Player.stop(); onDelete() }, modifier = Modifier.size(36.dp)) {
            Icon(Icons.Outlined.Delete, "Delete voice note", tint = Muted, modifier = Modifier.size(18.dp))
        } else Box(Modifier.width(6.dp))
    }
    val fails by Transcriber.failed.collectAsState()
    val line = when {
        c.text.isNotBlank() -> "\u201C${c.text}\u201D"
        c.id in working -> "Writing it down…"
        else -> null
    }
    if (line != null) androidx.compose.foundation.text.selection.SelectionContainer {
        Text(
            line, color = if (c.text.isNotBlank()) TextC else Muted, fontSize = 14.sp, lineHeight = 20.sp,
            modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
        )
    } else if (Transcriber.canRun(ctx)) Row(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(fails[c.id] ?: "Not written down yet", color = Muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
        Text(
            if (c.id in fails) "Try again" else "Write it down", color = BlueText, fontSize = 13.sp,
            modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable {
                VoiceClips.fetch(ctx, noteId, shared, c) { f ->
                    if (f == null) {
                        Transcriber.failed.value = Transcriber.failed.value + (c.id to "Couldn't load this voice note"); return@fetch
                    }
                    Transcriber.run(ctx, c) { text -> (onText ?: { t -> Notes.setClipText(noteId, c.id, t) })(text) }
                }
            }.padding(horizontal = 8.dp, vertical = 6.dp),
        )
    }
    }
}

/** Voice section of the note editor: clips with delete, and record / stop. */
@Composable
fun VoiceSection(noteId: String, shared: Boolean, clips: List<Clip>, onChange: (List<Clip>) -> Unit) {
    val ctx = LocalContext.current
    val recId by Recorder.recording.collectAsState()
    val recordingHere = recId != null
    var elapsed by remember { mutableLongStateOf(0L) }
    val latest by androidx.compose.runtime.rememberUpdatedState(clips)

    // Still editing: put it in the list. Already saved: put it on the saved note too.
    fun putText(clipId: String, text: String) {
        if (latest.any { it.id == clipId }) onChange(latest.map { if (it.id == clipId) it.copy(text = text) else it })
        Notes.setClipText(noteId, clipId, text)
    }

    fun stop() {
        val c = Recorder.stop(ctx)
        if (c == null) {
            Toast.makeText(ctx, "Too short. Hold on a bit longer next time.", Toast.LENGTH_SHORT).show(); return
        }
        onChange(latest + c)
        Transcriber.run(ctx, c) { text -> putText(c.id, text) }
    }

    fun start() {
        Player.stop()
        if (!Recorder.start(ctx) { stop() }) Toast.makeText(ctx, "Couldn't start the microphone", Toast.LENGTH_SHORT).show()
    }

    val mic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) start() else Toast.makeText(ctx, "Allow the microphone to record voice notes", Toast.LENGTH_LONG).show()
    }
    LaunchedEffect(recordingHere) {
        while (recordingHere) {
            elapsed = Recorder.elapsed(); delay(250)
        }
    }
    // Leaving the screen mid-recording keeps what was said.
    DisposableEffect(Unit) { onDispose { if (Recorder.recording.value != null) stop(); Player.stop() } }

    Caps("Voice")
    clips.forEach { c ->
        ClipRow(noteId, shared, c, showBy = shared, onText = { putText(c.id, it) }) { onChange(latest.filter { it.id != c.id }) }
    }
    if (recordingHere) {
        Row(
            Modifier.padding(top = 6.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFF2A1414))
                .border(1.dp, Red, RoundedCornerShape(14.dp)).padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(Red))
            Text("Recording", color = TextC, fontSize = 15.sp)
            Text("${durText(elapsed)} / ${durText(VoiceClips.MAX_MS)}", color = Muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
            Text(
                "Stop", color = Color.White, fontSize = 13.sp,
                modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(Red).clickable { stop() }
                    .padding(horizontal = 12.dp, vertical = 5.dp),
            )
        }
    } else {
        Row(
            Modifier.padding(top = 6.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(CardBg).clickable {
                if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) start()
                else mic.launch(Manifest.permission.RECORD_AUDIO)
            }.padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(MicIcon, null, tint = BlueText, modifier = Modifier.size(18.dp))
            Text(if (clips.isEmpty()) "  Record a voice note" else "  Add another", color = BlueText, fontSize = 14.sp)
        }
    }
    Column {
        Text(
            (if (shared) "Up to 3 minutes each. Both of you can hear them." else "Up to 3 minutes each. Kept on this phone only (not in the backup).") +
                if (Transcriber.canRun(ctx)) " English ones are written down too." else " Add a Google key in Settings to get English ones written down.",
            color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp),
        )
    }
}

/** Microphone. */
val MicIcon: androidx.compose.ui.graphics.vector.ImageVector by lazy {
    pathIcon(
        "Mic",
        "M12,14c1.66,0 3,-1.34 3,-3V5c0,-1.66 -1.34,-3 -3,-3S9,3.34 9,5v6c0,1.66 1.34,3 3,3zM17,11c0,2.76 -2.24,5 -5,5s-5,-2.24 -5,-5H5c0,3.53 2.61,6.43 6,6.92V21h2v-3.08c3.39,-0.49 6,-3.39 6,-6.92h-2z",
    )
}

/**
 * English voice notes written down by Gemini. The Google key is pasted in Settings and kept only on
 * this phone (its own file, never in the backup or the code). Without a key, nothing is sent.
 */
object Transcriber {
    private val MODELS = listOf("gemini-3.1-flash-lite", "gemini-3.5-flash-lite")
    /** clipId -> why it couldn't be written down (shown under the clip with Try again). */
    val failed = MutableStateFlow<Map<String, String>>(emptyMap())
    val working = MutableStateFlow<Set<String>>(emptySet())

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("secrets", Context.MODE_PRIVATE)
    /** The key in use: one pasted on this phone, else the one set up for us in Firebase. */
    fun key(ctx: Context): String = ownKey(ctx).ifBlank { cloudKey(ctx) }
    fun ownKey(ctx: Context): String = prefs(ctx).getString("geminiKey", "") ?: ""
    fun cloudKey(ctx: Context): String = prefs(ctx).getString("cloudKey", "") ?: ""
    fun setKey(ctx: Context, k: String) = prefs(ctx).edit().putString("geminiKey", k.trim()).apply()

    /** users/{me}/private/keys: written by our private sync job; only this account can read it. */
    fun listenCloud(ctx: Context, uid: String) {
        if (uid.isBlank()) return
        com.google.firebase.firestore.FirebaseFirestore.getInstance()
            .document("users/$uid/private/keys").addSnapshotListener { snap, _ ->
                val k = snap?.getString("gemini")?.trim().orEmpty()
                if (snap != null) prefs(ctx).edit().putString("cloudKey", k).apply()
            }
    }

    /** Calls [done] on the main thread with the English text, or not at all (not English, no key, failed). */
    /** The phone's own speech-to-text can do it, or Gemini as a backup. */
    fun canRun(ctx: Context) = PhoneStt.available(ctx) || key(ctx).isNotBlank()

    /** Phone speech-to-text first (free, on the phone); Gemini only if that heard nothing. Main thread. */
    fun run(ctx: Context, c: Clip, done: (String) -> Unit) {
        val f = VoiceClips.file(ctx, c.id)
        if (!canRun(ctx) || !f.exists() || c.id in working.value) return
        working.value = working.value + c.id
        failed.value = failed.value - c.id
        val main = android.os.Handler(android.os.Looper.getMainLooper())

        fun ok(text: String) { working.value = working.value - c.id; done(text) }
        fun fail(why: String) { working.value = working.value - c.id; failed.value = failed.value + (c.id to why) }

        fun viaGemini(phoneWhy: String?) {
            val k = key(ctx)
            if (k.isBlank()) return fail(phoneWhy ?: "Couldn't hear any words")
            Thread {
                val res = runCatching { ask(k, f) }.getOrElse { Result.failure(it) }
                main.post {
                    val text = res.getOrNull()
                    if (!text.isNullOrBlank()) ok(text)
                    else fail(res.exceptionOrNull()?.let { reason(it) } ?: phoneWhy ?: "Nothing to write down")
                }
            }.start()
        }

        if (PhoneStt.available(ctx)) PhoneStt.run(ctx, f, c.dur) { text, why ->
            if (!text.isNullOrBlank()) ok(text) else viaGemini(why)
        } else viaGemini(null)
    }

    private class Why(msg: String) : Exception(msg)
    private fun reason(e: Throwable) = when (e) {
        is Why -> e.message.orEmpty()
        is java.io.IOException -> "No connection to Gemini"
        else -> "Couldn't read Gemini's answer"
    }

    private fun ask(key: String, f: File): Result<String> {
        val prompt = "This is a short voice note from a family reminders app. If the speech is mainly English, " +
            "write down exactly what is said, with punctuation, no extra words. If it is mainly another language, return english false. " +
            "Return JSON only: {\"english\": true or false, \"text\": \"...\"}"
        val body = JSONObject().put(
            "contents", JSONArray().put(
                JSONObject().put(
                    "parts", JSONArray()
                        .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "audio/mp4")
                            .put("data", android.util.Base64.encodeToString(f.readBytes(), android.util.Base64.NO_WRAP))))
                        .put(JSONObject().put("text", prompt)),
                ),
            ),
        ).put("generationConfig", JSONObject().put("temperature", 0).put("responseMimeType", "application/json"))
        var why = "Gemini didn't answer"
        for (model in MODELS) for (attempt in 0..1) {
            val c = java.net.URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
                .openConnection() as java.net.HttpURLConnection
            c.requestMethod = "POST"
            c.connectTimeout = 20_000
            c.readTimeout = 60_000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("x-goog-api-key", key)
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            if (code == 503 && attempt == 0) {
                Thread.sleep(3_000); continue // busy; try once more
            }
            if (code != 200) {
                val msg = runCatching {
                    JSONObject(c.errorStream.bufferedReader().readText()).getJSONObject("error").optString("message")
                }.getOrNull().orEmpty().take(120)
                why = "Gemini said no ($code). $msg".trim()
                break // next model
            }
            val out = JSONObject(c.inputStream.bufferedReader().readText())
            val parts = out.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
            val txt = (0 until parts.length()).map { parts.getJSONObject(it) }
                .filter { !it.optBoolean("thought") }.joinToString("") { it.optString("text") }
            val j = JSONObject(txt.substring(txt.indexOf('{'), txt.lastIndexOf('}') + 1))
            if (!j.optBoolean("english")) return Result.failure(Why("Not English, so not written down"))
            val t = j.optString("text").trim().take(4000)
            return if (t.isBlank()) Result.failure(Why("Couldn't hear any words")) else Result.success(t)
        }
        return Result.failure(Why(why))
    }
}
