@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.personal.remindme

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Icon
import android.icu.text.BreakIterator
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val ytRx = Regex("(?:https?://)?(?:[a-z]+\\.)?(?:youtube\\.com|youtu\\.be)/\\S+", RegexOption.IGNORE_CASE)

/** The first YouTube link in a note, or null. */
fun youtubeLink(text: String): String? = ytRx.find(text)?.value?.trimEnd('.', ',', ')', ';')
    ?.let { if (it.startsWith("http", true)) it else "https://$it" }

/**
 * Home screen icons that play a note's YouTube link. Each is a pinned shortcut with an emoji for its picture.
 * The link is remembered here (this phone only) and follows the note when it's edited.
 */
object SongIcons {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("songs", Context.MODE_PRIVATE)
    private fun sid(noteId: String) = "song_$noteId"
    private fun manager(ctx: Context) = ctx.getSystemService(ShortcutManager::class.java)

    fun url(ctx: Context, noteId: String): String? = prefs(ctx).getString("url_$noteId", null)
    fun emoji(ctx: Context, noteId: String): String? = prefs(ctx).getString("emoji_$noteId", null)
    fun name(ctx: Context, noteId: String): String? = prefs(ctx).getString("name_$noteId", null)

    fun isPinned(ctx: Context, noteId: String): Boolean =
        runCatching { manager(ctx).pinnedShortcuts.any { it.id == sid(noteId) } }.getOrDefault(false)

    /** Notes changed: icons made from them play the new link. A deleted note's icon keeps its last one. */
    fun sync(ctx: Context, notes: List<Note>) {
        val p = prefs(ctx)
        notes.forEach { n ->
            val old = p.getString("url_${n.id}", null) ?: return@forEach
            val now = youtubeLink(n.text)
            if (now != null && now != old) p.edit().putString("url_${n.id}", now).apply()
        }
    }

    private fun info(ctx: Context, noteId: String, name: String, emoji: String): ShortcutInfo =
        ShortcutInfo.Builder(ctx, sid(noteId)).setShortLabel(name).setLongLabel(name)
            .setIcon(Icon.createWithAdaptiveBitmap(draw(ctx, emoji)))
            .setIntent(
                Intent(ctx, SongActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra("note", noteId)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            ).build()

    private fun remember(ctx: Context, noteId: String, url: String, name: String, emoji: String) = prefs(ctx).edit()
        .putString("url_$noteId", url).putString("name_$noteId", name).putString("emoji_$noteId", emoji).apply()

    /** Asks the phone to put the icon on the home screen. False if this phone can't. */
    fun add(ctx: Context, noteId: String, url: String, name: String, emoji: String): Boolean {
        val m = manager(ctx)
        if (!m.isRequestPinShortcutSupported) return false
        remember(ctx, noteId, url, name, emoji)
        return runCatching { m.requestPinShortcut(info(ctx, noteId, name, emoji), null) }.getOrDefault(false)
    }

    /** Changes the emoji and name of the icon that's already there. */
    fun update(ctx: Context, noteId: String, url: String, name: String, emoji: String): Boolean {
        remember(ctx, noteId, url, name, emoji)
        return runCatching { manager(ctx).updateShortcuts(listOf(info(ctx, noteId, name, emoji))) }.getOrDefault(false)
    }

    /** The emoji in the middle of a dark tile. The phone cuts it to its own icon shape. */
    private fun draw(ctx: Context, emoji: String): Bitmap {
        val size = (108 * ctx.resources.displayMetrics.density).toInt()
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(0xFF1A1A1D.toInt())
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFEDEDF0.toInt(); textAlign = Paint.Align.CENTER; textSize = size * 0.36f
        }
        c.drawText(emoji, size / 2f, size / 2f - (p.ascent() + p.descent()) / 2f, p)
        return bmp
    }
}

/** Opened by a song icon: goes straight to YouTube, shows nothing of its own. */
class SongActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra("note").orEmpty()
        val url = Notes.get(id)?.let { youtubeLink(it.text) } ?: SongIcons.url(this, id)
        if (url == null) Toast.makeText(this, "This song's link is gone. Add it again from the note.", Toast.LENGTH_LONG).show()
        else play(url)
        finish()
    }

    private fun play(url: String) {
        val uri = Uri.parse(url)
        val pkg = if (uri.host.orEmpty().startsWith("music.", true)) "com.google.android.apps.youtube.music" else "com.google.android.youtube"
        val view = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(Intent(view).setPackage(pkg))
        } catch (_: ActivityNotFoundException) {
            // No YouTube app: let the browser have it.
            runCatching { startActivity(view) }
                .onFailure { Toast.makeText(this, "Couldn't open YouTube", Toast.LENGTH_LONG).show() }
        }
    }
}

private val songEmojis = listOf("🎵", "🌙", "👶", "🪔", "🎧", "☀️", "🏃", "❤️", "🎬")

/** The last whole emoji typed (some are several characters long). */
private fun lastEmoji(s: String): String {
    val t = s.trim()
    if (t.isEmpty()) return ""
    val b = BreakIterator.getCharacterInstance().apply { setText(t) }
    val end = b.last()
    return t.substring(b.previous(), end)
}

/** Button under a note with a YouTube link, and the sheet to pick its emoji and name. */
@Composable
fun SongIconButton(n: Note, modifier: Modifier = Modifier) {
    val url = youtubeLink(n.text) ?: return
    val ctx = LocalContext.current
    var open by remember { mutableStateOf(false) }
    Row(modifier) { Pill("Add to home screen", false) { open = true } }
    if (!open) return

    val pinned = remember { SongIcons.isPinned(ctx, n.id) }
    var emoji by remember { mutableStateOf(SongIcons.emoji(ctx, n.id) ?: songEmojis[0]) }
    var own by remember { mutableStateOf(emoji !in songEmojis) }
    var name by remember { mutableStateOf(SongIcons.name(ctx, n.id) ?: n.title.trim().ifBlank { "Song" }.take(20)) }

    fun add() {
        val ok = SongIcons.add(ctx, n.id, url, name.trim().ifBlank { "Song" }, emoji.ifBlank { songEmojis[0] })
        if (!ok) Toast.makeText(ctx, "This phone's home screen can't add icons from apps", Toast.LENGTH_LONG).show()
        open = false
    }

    ModalBottomSheet(
        onDismissRequest = { open = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = SheetBg,
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 28.dp).imePadding()) {
            BigTitle("Pick an icon", 22)
            Caps("Emoji")
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                (songEmojis + "+").chunked(5).forEach { line ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        line.forEach { e ->
                            val plus = e == "+"
                            val on = if (plus) own else !own && emoji == e
                            val shape = RoundedCornerShape(14.dp)
                            Box(
                                Modifier.weight(1f).height(52.dp).clip(shape).background(if (on) BlueBg else CardBg)
                                    .then(if (on) Modifier.border(1.5.dp, Blue, shape) else Modifier)
                                    .clickable {
                                        if (plus) {
                                            own = true; if (emoji in songEmojis) emoji = ""
                                        } else {
                                            own = false; emoji = e
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) { Text(if (plus && own && emoji.isNotBlank()) emoji else e, color = BlueText, fontSize = 24.sp) }
                        }
                    }
                }
            }
            if (own) OutlinedTextField(
                value = emoji, onValueChange = { emoji = lastEmoji(it) }, singleLine = true,
                shape = FieldShape, colors = fieldColors(),
                placeholder = { Text("Any emoji from your keyboard") },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
            Caps("Name")
            OutlinedTextField(
                value = name, onValueChange = { name = it.take(20) }, singleLine = true,
                shape = FieldShape, colors = fieldColors(), modifier = Modifier.fillMaxWidth(),
            )
            Column(Modifier.padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (pinned) {
                    BigButton("Update the icon", Blue, OnAccent) {
                        val ok = SongIcons.update(ctx, n.id, url, name.trim().ifBlank { "Song" }, emoji.ifBlank { songEmojis[0] })
                        Toast.makeText(ctx, if (ok) "Icon updated" else "Couldn't update the icon", Toast.LENGTH_SHORT).show()
                        open = false
                    }
                    BigButton("Add it again", CardBg, BlueText) { add() }
                } else BigButton("Add to home screen", Blue, OnAccent) { add() }
            }
            Text(
                "If no icon appears, allow \"Home screen shortcuts\" for Geddydun in the phone's app settings.",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp),
            )
        }
    }
}
