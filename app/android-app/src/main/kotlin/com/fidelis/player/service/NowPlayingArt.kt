package com.fidelis.player.service

import android.app.PendingIntent
import android.app.WallpaperManager
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.widget.RemoteViews
import com.fidelis.player.MainActivity
import com.fidelis.player.R
import com.fidelis.playback.QueueItem

/** The playing track's cover as a small bitmap, decoded once per track (for the notification, lock screen and widget). */
object NowPlayingArt {
    @Volatile private var key: String? = null
    @Volatile var bitmap: Bitmap? = null; private set

    /** The cover of track [id] if it is the one loaded (never the previous track's while the next one loads). */
    fun bitmapFor(id: String?): Bitmap? = if (id != null && key == id) bitmap else null

    /** Loads the cover of [item] (off the main thread), at most 512 px. Returns null when the file has none. */
    fun load(item: QueueItem): Bitmap? {
        if (key == item.id) return bitmap
        val b = runCatching {
            val pic = com.fidelis.codec.flac.Decoders.open(item.open()).use { d -> d.pictures.firstOrNull { it.isFrontCover } ?: d.pictures.firstOrNull() } ?: return@runCatching null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(pic.data, 0, pic.data.size, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 512 && bounds.outHeight / (sample * 2) >= 512) sample *= 2
            BitmapFactory.decodeByteArray(pic.data, 0, pic.data.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull()
        key = item.id; bitmap = b
        return b
    }
}

/**
 * Home-screen widget: the cover, title, artist and album, the controls, and a background made from the cover (its
 * colours, softened and darkened so white text stays readable). The last song is kept on disk, so the widget still
 * shows it after Android closes the app. Tapping the cover or the text opens Fidelis.
 */
class PlayerWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) = push(ctx, current(ctx))

    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            ACTION_TOGGLE, ACTION_NEXT, ACTION_PREV -> {
                val svc = PlayerService.running
                if (svc == null) { ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return }
                when (intent.action) { ACTION_TOGGLE -> svc.toggle(); ACTION_NEXT -> svc.next(); ACTION_PREV -> svc.previous() }
            }
            else -> super.onReceive(ctx, intent)
        }
    }

    data class State(val title: String, val artist: String, val playing: Boolean, val art: Bitmap?, val album: String = "", val key: String? = null)

    companion object {
        const val ACTION_TOGGLE = "com.fidelis.player.widget.TOGGLE"
        const val ACTION_NEXT = "com.fidelis.player.widget.NEXT"
        const val ACTION_PREV = "com.fidelis.player.widget.PREV"
        private val EMPTY = State("Fidelis", "Tap to open", false, null)
        @Volatile private var last: State? = null
        /** The covers drawn for [drawnFor] (the cover and background are made once per track, not on every update). */
        @Volatile private var drawnFor: String? = null
        @Volatile private var drawn: Pair<Bitmap, Bitmap>? = null

        private fun prefs(ctx: Context) = ctx.getSharedPreferences("widget", Context.MODE_PRIVATE)
        private fun artFile(ctx: Context) = java.io.File(ctx.filesDir, "widget-art.png")

        /** What the widget shows now: the last pushed state, or the one saved before Android closed the app. */
        fun current(ctx: Context): State = last ?: run {
            val p = prefs(ctx)
            val title = p.getString("title", null) ?: return@run EMPTY
            val art = artFile(ctx).takeIf { it.isFile }?.let { runCatching { BitmapFactory.decodeFile(it.path) }.getOrNull() }
            State(title, p.getString("artist", "") ?: "", false, art, p.getString("album", "") ?: "", p.getString("key", null))
        }

        /** Saves the song (and its cover, once per track) so the widget survives the app being closed. */
        private fun save(ctx: Context, s: State, previous: State?) {
            if (s.key == null) return
            prefs(ctx).edit().putString("title", s.title).putString("artist", s.artist).putString("album", s.album).putString("key", s.key).apply()
            if (previous?.key == s.key && (previous.art != null) == (s.art != null)) return
            val f = artFile(ctx)
            if (s.art == null) f.delete()
            else runCatching {
                val tmp = java.io.File(f.path + ".tmp")
                tmp.outputStream().use { Bitmap.createScaledBitmap(s.art, 256, 256, true).compress(Bitmap.CompressFormat.PNG, 100, it) }
                tmp.renameTo(f)
            }
        }

        private fun pi(ctx: Context, action: String, code: Int) = PendingIntent.getBroadcast(ctx, code,
            Intent(ctx, PlayerWidget::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        /** Redraws every Fidelis widget. Cheap when nothing is placed. */
        fun push(ctx: Context, s: State) {
            val previous = last
            last = s
            runCatching { save(ctx, s, previous) }
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = runCatching { mgr.getAppWidgetIds(ComponentName(ctx, PlayerWidget::class.java)) }.getOrNull() ?: return
            if (ids.isEmpty()) return
            mgr.updateAppWidget(ids, views(ctx, s))
        }

        /** The widget's views for [s] (also rendered by the screenshot test). */
        fun views(ctx: Context, s: State): RemoteViews {
            val v = RemoteViews(ctx.packageName, R.layout.widget_player)
            v.setTextViewText(R.id.widget_title, s.title)
            v.setTextViewText(R.id.widget_artist, s.artist)
            v.setTextViewText(R.id.widget_album, s.album)
            v.setViewVisibility(R.id.widget_album, if (s.album.isBlank()) android.view.View.GONE else android.view.View.VISIBLE)
            val art = s.art
            if (art != null) {
                val id = s.key ?: s.title
                val (cover, bg) = drawn?.takeIf { drawnFor == id } ?: (rounded(art, 264, 28f) to background(art, 800, 352, 60f)).also { drawn = it; drawnFor = id }
                v.setImageViewBitmap(R.id.widget_art, cover)
                v.setImageViewBitmap(R.id.widget_bg, bg)
            } else {
                v.setImageViewResource(R.id.widget_art, R.drawable.widget_art_placeholder)
                v.setImageViewResource(R.id.widget_bg, R.drawable.widget_bg)
            }
            v.setImageViewResource(R.id.widget_toggle, if (s.playing) R.drawable.ic_ctl_pause else R.drawable.ic_ctl_play)
            v.setContentDescription(R.id.widget_toggle, if (s.playing) "Pause" else "Play")
            v.setOnClickPendingIntent(R.id.widget_toggle, pi(ctx, ACTION_TOGGLE, 1))
            v.setOnClickPendingIntent(R.id.widget_next, pi(ctx, ACTION_NEXT, 2))
            v.setOnClickPendingIntent(R.id.widget_prev, pi(ctx, ACTION_PREV, 3))
            val open = PendingIntent.getActivity(ctx, 4, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            v.setOnClickPendingIntent(R.id.widget_art, open); v.setOnClickPendingIntent(R.id.widget_title, open); v.setOnClickPendingIntent(R.id.widget_artist, open)
            return v
        }

        /** The cover, square, with rounded corners (widgets cannot clip an image themselves on every Android version). */
        fun rounded(src: Bitmap, side: Int, radius: Float): Bitmap {
            val out = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            c.drawRoundRect(android.graphics.RectF(0f, 0f, side.toFloat(), side.toFloat()), radius, radius, p)
            p.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_IN)
            val sq = minOf(src.width, src.height)
            c.drawBitmap(src, Rect((src.width - sq) / 2, (src.height - sq) / 2, (src.width + sq) / 2, (src.height + sq) / 2), Rect(0, 0, side, side), p)
            return out
        }

        /**
         * The background from the cover: its colours, blurred (shrunk to a few pixels and stretched back), washed with
         * its accent and darkened toward the text side so white text always reads; rounded like the system's widgets.
         */
        fun background(src: Bitmap, w: Int, h: Int, radius: Float): Bitmap {
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            val clip = android.graphics.Path().apply { addRoundRect(android.graphics.RectF(0f, 0f, w.toFloat(), h.toFloat()), radius, radius, android.graphics.Path.Direction.CW) }
            c.clipPath(clip)
            val small = Bitmap.createScaledBitmap(src, 48, 48, true)
            val accent = com.fidelis.playback.ArtPalette.accent(IntArray(48 * 48).also { small.getPixels(it, 0, 48, 0, 0, 48, 48) })
            // Two passes of shrinking make a smooth blur without RenderScript.
            val blurred = Bitmap.createScaledBitmap(Bitmap.createScaledBitmap(Bitmap.createScaledBitmap(src, 16, 16, true), 3, 2, true), w / 8, h / 8, true)
            c.drawBitmap(blurred, null, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
            c.drawColor((accent and 0x00FFFFFF) or 0x59000000)
            val shade = android.graphics.LinearGradient(0f, 0f, w.toFloat(), 0f, intArrayOf(0x4D000000, 0x99000000.toInt()), null, android.graphics.Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), Paint().apply { shader = shade })
            return out
        }
    }
}

/**
 * Optional: the playing album's cover as the lock-screen wallpaper. Android lets apps set the lock
 * wallpaper but not read the one you had, so on stop Fidelis removes its picture and the lock
 * screen shows your home-screen wallpaper (a separate lock picture is not restored).
 */
object LockScreenArt {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ui", Context.MODE_PRIVATE)
    fun enabled(ctx: Context) = prefs(ctx).getBoolean("lock_art", false)
    fun setEnabled(ctx: Context, on: Boolean) { prefs(ctx).edit().putBoolean("lock_art", on).apply(); if (!on) clear(ctx) }
    @Volatile private var shownFor: String? = null

    /** Shows [art] for track [key] (once per track). */
    fun show(ctx: Context, key: String, art: Bitmap) {
        if (!enabled(ctx) || shownFor == key) return
        runCatching {
            val dm = ctx.resources.displayMetrics
            val w = dm.widthPixels; val h = dm.heightPixels
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            // A soft background: the cover shrunk to 24 px and stretched (a cheap blur), dimmed.
            val tiny = Bitmap.createScaledBitmap(art, 24, 24, true)
            val p = Paint(Paint.FILTER_BITMAP_FLAG)
            c.drawBitmap(tiny, null, Rect(-w / 4, -h / 8, w + w / 4, h + h / 8), p)
            c.drawColor(0x66000000)
            val side = (w * 0.82).toInt(); val left = (w - side) / 2; val top = (h * 0.38).toInt() - side / 2
            c.drawBitmap(art, null, Rect(left, top, left + side, top + side), p)
            WallpaperManager.getInstance(ctx).setBitmap(out, null, true, WallpaperManager.FLAG_LOCK)
            shownFor = key
        }
    }

    /** Removes Fidelis' lock picture (the home-screen wallpaper shows again). */
    fun clear(ctx: Context) {
        if (shownFor == null) return
        runCatching { WallpaperManager.getInstance(ctx).clear(WallpaperManager.FLAG_LOCK) }
        shownFor = null
    }
}
