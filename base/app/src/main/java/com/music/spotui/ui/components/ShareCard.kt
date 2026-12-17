package com.music.spotui.ui.components

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.content.FileProvider
import com.bumptech.glide.Glide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * "Share as image": a 1080x1920 story card (blurred cover background, large cover, title,
 * artist, Myspoti wordmark) written to cache/shared/ and handed out through the FileProvider,
 * so Instagram / WhatsApp stories and the like can pick it up.
 */
object ShareCard {
    private const val W = 1080
    private const val H = 1920

    /** Renders and shares the card; does nothing if the image cannot be produced. */
    suspend fun share(context: Context, title: String, artist: String, coverUri: String, chooserTitle: String) {
        val file = withContext(Dispatchers.IO) {
            runCatching {
                val cover = loadCover(context, coverUri)
                val card = render(title, artist, cover)
                val dir = File(context.cacheDir, "shared").apply { mkdirs() }
                dir.listFiles()?.forEach { it.delete() }
                File(dir, "myspoti_card.png").also { f ->
                    f.outputStream().use { card.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
            }.getOrNull()
        } ?: return
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, chooserTitle).apply {
            if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }

    /** A story card of [lines] (1–4) over the song's blurred cover, title and artist at the foot. */
    suspend fun lyricCard(context: Context, lines: List<String>, title: String, artist: String, coverUri: String, style: Int = 0, fontScale: Float = 1f, ink: Int = 0): File? =
        withContext(Dispatchers.IO) {
            runCatching {
                val cover = loadCover(context, coverUri)
                val card = renderLyrics(context, lines, title, artist, cover, style, fontScale, ink)
                val dir = File(context.cacheDir, "shared").apply { mkdirs() }
                dir.listFiles()?.filter { it.name.startsWith("lyric_") }?.forEach { it.delete() }
                File(dir, "lyric_card.png").also { f ->
                    f.outputStream().use { card.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
            }.getOrNull()
        }

    /**
     * Opens Instagram's own share screen with the card (its Story option is the first one there).
     * The old story-only action (`com.instagram.share.ADD_TO_STORY`) is not used: current
     * Instagram versions open and close at once on it. False when Instagram is not installed.
     */
    fun shareToInstagramStory(context: Context, file: File): Boolean {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        // Instagram reads the file through the provider; grant it explicitly as well as the flag.
        runCatching { context.grantUriPermission("com.instagram.android", uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val send = Intent(Intent.ACTION_SEND).apply {
            setPackage("com.instagram.android")
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = android.content.ClipData.newRawUri("lyrics card", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (send.resolveActivity(context.packageManager) == null) return false
        return runCatching {
            if (context !is android.app.Activity) send.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(send)
            true
        }.getOrDefault(false)
    }

    /** The card to any app that takes an image (the system chooser). */
    fun shareImage(context: Context, file: File, chooserTitle: String): Boolean {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = android.content.ClipData.newRawUri("lyrics card", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, chooserTitle).apply {
            if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(chooser); true }.getOrDefault(false)
    }

    private fun renderLyrics(context: Context, lines: List<String>, title: String, artist: String, cover: Bitmap?, style: Int, fontScale: Float, ink: Int): Bitmap {
        val out = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        // 0: dark over the blurred cover. 1: light card. 2: deep gradient. 3: black, big quote.
        when (style) {
            1 -> {
                c.drawColor(Color.rgb(246, 246, 248))
                if (cover != null) {
                    val box = RectF(90f, 150f, W - 90f, 150f + (W - 180f))
                    val layer = c.saveLayer(box, null)
                    paint.color = Color.BLACK
                    c.drawRoundRect(box, 28f, 28f, paint)
                    paint.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_IN)
                    c.drawBitmap(cover, null, box, paint)
                    paint.xfermode = null
                    c.restoreToCount(layer)
                }
            }
            2 -> {
                paint.shader = LinearGradient(0f, 0f, W.toFloat(), H.toFloat(),
                    intArrayOf(Color.rgb(24, 30, 66), Color.rgb(96, 42, 120), Color.rgb(12, 12, 20)), null, Shader.TileMode.CLAMP)
                c.drawRect(0f, 0f, W.toFloat(), H.toFloat(), paint)
                paint.shader = null
            }
            3 -> c.drawColor(Color.BLACK)
            else -> drawBackdrop(c, paint, cover)
        }
        val light = style == 1
        val defaultText = if (light) Color.rgb(20, 20, 24) else Color.WHITE
        val textColor = when (ink) {
            1 -> Color.rgb(20, 20, 24)
            2 -> Color.rgb(29, 185, 84)
            else -> defaultText
        }
        val mutedColor = if (light && ink == 0) Color.rgb(20, 20, 24) else Color.argb(200, Color.red(textColor), Color.green(textColor), Color.blue(textColor))
        // A Persian/Arabic font of our own: the system fallback renders those glyphs badly.
        val persian = Regex("[\u0600-\u06FF]").containsMatchIn(lines.joinToString(" ") + title + artist)
        val lyricTypeface = if (persian) runCatching { androidx.core.content.res.ResourcesCompat.getFont(context, app.myspoti.engine.R.font.vazirmatn) }.getOrNull() else null

        val text = lines.map { it.trim() }.filter { it.isNotEmpty() && it != "♪" }.take(6)
        val body = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textColor
            textSize = when {
                text.size <= 1 -> 118f
                text.size == 2 -> 96f
                text.size <= 4 -> 78f
                else -> 64f
            } * fontScale
            typeface = lyricTypeface ?: Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val textW = W - 180
        val layout = StaticLayout.Builder.obtain(text.joinToString("\n"), 0, text.joinToString("\n").length, body, textW)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, 1.12f)
            .setMaxLines(6)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
        // A soft quote mark above the words.
        val quote = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (style == 3) Color.argb(235, 255, 255, 255) else Color.argb(110, 255, 255, 255); textSize = 190f
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        }
        c.drawText("“", 92f, 470f, quote)
        val y = if (style == 1) 150f + (W - 180f) + 110f else ((H - layout.height) / 2f - 40f).coerceAtLeast(560f)
        c.save(); c.translate(90f, y); layout.draw(c); c.restore()

        val footY = H - 320f
        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textColor; textSize = 44f * fontScale; typeface = lyricTypeface ?: Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val artistPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = mutedColor; textSize = 36f * fontScale; textAlign = Paint.Align.CENTER
        }
        c.drawText(title, W / 2f, footY, titlePaint)
        c.drawText(artist, W / 2f, footY + 54f, artistPaint)
        val mark = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (light) Color.argb(150, 20, 20, 24) else Color.argb(170, 255, 255, 255); textSize = 36f; textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD); letterSpacing = 0.12f
        }
        c.drawText("ORPHEON", W / 2f, H - 130f, mark)
        return out
    }

    private fun drawBackdrop(c: Canvas, paint: Paint, cover: Bitmap?) {
        c.drawColor(Color.rgb(18, 18, 18))
        if (cover != null) {
            val tiny = Bitmap.createScaledBitmap(cover, 16, 16, true)
            c.drawBitmap(tiny, null, RectF(-200f, -200f, W + 200f, H + 200f), paint)
        }
        paint.shader = LinearGradient(0f, 0f, 0f, H.toFloat(),
            intArrayOf(Color.argb(130, 0, 0, 0), Color.argb(185, 0, 0, 0), Color.argb(240, 0, 0, 0)), null, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, W.toFloat(), H.toFloat(), paint)
        paint.shader = null
    }

    private fun loadCover(context: Context, uri: String): Bitmap? {
        if (uri.isBlank()) return null
        val bmp = runCatching {
            Glide.with(context.applicationContext).asBitmap().load(uri).submit(1000, 1000).get()
        }.getOrNull() ?: return null
        return if (bmp.config == Bitmap.Config.HARDWARE) bmp.copy(Bitmap.Config.ARGB_8888, false) else bmp
    }

    private fun render(title: String, artist: String, cover: Bitmap?): Bitmap {
        val out = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        // Background: the cover shrunk to a few pixels and stretched back is a cheap blur.
        c.drawColor(Color.rgb(18, 18, 18))
        if (cover != null) {
            val tiny = Bitmap.createScaledBitmap(cover, 16, 16, true)
            c.drawBitmap(tiny, null, RectF(-200f, -200f, W + 200f, H + 200f), paint)
        }
        paint.shader = LinearGradient(0f, 0f, 0f, H.toFloat(),
            intArrayOf(Color.argb(120, 0, 0, 0), Color.argb(170, 0, 0, 0), Color.argb(230, 0, 0, 0)), null, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, W.toFloat(), H.toFloat(), paint)
        paint.shader = null

        // Cover: large, centred, rounded.
        val side = 840f
        val left = (W - side) / 2f
        val top = 380f
        val box = RectF(left, top, left + side, top + side)
        if (cover != null) {
            val layer = c.saveLayer(box, null)
            c.drawRoundRect(box, 36f, 36f, paint.apply { color = Color.BLACK })
            paint.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_IN)
            c.drawBitmap(cover, null, box, paint)
            paint.xfermode = null
            c.restoreToCount(layer)
        } else {
            paint.color = Color.rgb(40, 40, 40)
            c.drawRoundRect(box, 36f, 36f, paint)
        }

        // Title (up to two lines) and artist.
        val textW = (W - 160)
        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = 62f; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val titleLayout = StaticLayout.Builder.obtain(title, 0, title.length, titlePaint, textW)
            .setAlignment(Layout.Alignment.ALIGN_CENTER).setMaxLines(2).setEllipsize(TextUtils.TruncateAt.END).build()
        c.save(); c.translate(80f, top + side + 80f); titleLayout.draw(c); c.restore()
        val artistPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 255, 255, 255); textSize = 46f }
        val artistLayout = StaticLayout.Builder.obtain(artist, 0, artist.length, artistPaint, textW)
            .setAlignment(Layout.Alignment.ALIGN_CENTER).setMaxLines(1).setEllipsize(TextUtils.TruncateAt.END).build()
        c.save(); c.translate(80f, top + side + 80f + titleLayout.height + 24f); artistLayout.draw(c); c.restore()

        // Wordmark.
        val mark = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(170, 255, 255, 255); textSize = 40f; textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD); letterSpacing = 0.12f
        }
        c.drawText("ORPHEON", W / 2f, H - 150f, mark)
        return out
    }
}
