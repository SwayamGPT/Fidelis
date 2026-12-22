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

/** Home-screen widget: cover, title, artist and controls; tapping the cover or title opens Fidelis. */
class PlayerWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) = push(ctx, last)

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

    data class State(val title: String, val artist: String, val playing: Boolean, val art: Bitmap?)

    companion object {
        const val ACTION_TOGGLE = "com.fidelis.player.widget.TOGGLE"
        const val ACTION_NEXT = "com.fidelis.player.widget.NEXT"
        const val ACTION_PREV = "com.fidelis.player.widget.PREV"
        @Volatile private var last = State("Fidelis", "Tap to open", false, null)

        private fun pi(ctx: Context, action: String, code: Int) = PendingIntent.getBroadcast(ctx, code,
            Intent(ctx, PlayerWidget::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        /** Redraws every Fidelis widget. Cheap when nothing is placed. */
        fun push(ctx: Context, s: State) {
            last = s
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = runCatching { mgr.getAppWidgetIds(ComponentName(ctx, PlayerWidget::class.java)) }.getOrNull() ?: return
            if (ids.isEmpty()) return
            val v = RemoteViews(ctx.packageName, R.layout.widget_player)
            v.setTextViewText(R.id.widget_title, s.title)
            v.setTextViewText(R.id.widget_artist, s.artist)
            if (s.art != null) v.setImageViewBitmap(R.id.widget_art, Bitmap.createScaledBitmap(s.art, 192, 192, true)) else v.setImageViewResource(R.id.widget_art, R.mipmap.ic_launcher)
            v.setImageViewResource(R.id.widget_toggle, if (s.playing) R.drawable.ic_ctl_pause else R.drawable.ic_ctl_play)
            v.setOnClickPendingIntent(R.id.widget_toggle, pi(ctx, ACTION_TOGGLE, 1))
            v.setOnClickPendingIntent(R.id.widget_next, pi(ctx, ACTION_NEXT, 2))
            v.setOnClickPendingIntent(R.id.widget_prev, pi(ctx, ACTION_PREV, 3))
            val open = PendingIntent.getActivity(ctx, 4, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            v.setOnClickPendingIntent(R.id.widget_art, open); v.setOnClickPendingIntent(R.id.widget_title, open)
            mgr.updateAppWidget(ids, v)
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
