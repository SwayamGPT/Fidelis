package com.fidelis.player.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.fidelis.player.service.PlayerWidget
import org.junit.Rule
import org.junit.Test

/** The home-screen widget as Android draws it (its real RemoteViews), with covers of different colours and none. */
class WidgetShotsTest {
    @get:Rule val paparazzi = Paparazzi(deviceConfig = DeviceConfig.PIXEL_6, maxPercentDifference = 0.1)

    /** A stand-in cover: a diagonal gradient with a disc, in two colours. */
    private fun cover(a: Int, b: Int): Bitmap = Bitmap.createBitmap(600, 600, Bitmap.Config.ARGB_8888).also { bmp ->
        val c = Canvas(bmp)
        c.drawRect(0f, 0f, 600f, 600f, Paint().apply { shader = LinearGradient(0f, 0f, 600f, 600f, a, b, Shader.TileMode.CLAMP) })
        c.drawCircle(300f, 300f, 140f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF2B84B.toInt() })
    }

    @Test fun widgets() {
        val ctx = paparazzi.context
        val states = listOf(
            PlayerWidget.State("Night Signal", "Aurora Lanes", true, cover(0xFF1E6FD9.toInt(), 0xFF0B1E3C.toInt()), "Night Signal (2024)", "a"),
            PlayerWidget.State("Glass Harbour", "Aurora Lanes", false, cover(0xFFD93A1E.toInt(), 0xFF3C0B14.toInt()), "Night Signal (2024)", "b"),
            PlayerWidget.State("A very long song title that does not fit on one line", "Someone With A Long Name", true,
                cover(0xFF2EC46A.toInt(), 0xFF0B3C22.toInt()), "An album", "c"),
            PlayerWidget.State("Fidelis", "Tap to open", false, null),
        )
        val column = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 48, 24, 24); setBackgroundColor(0xFF6E7681.toInt()) }
        val dp = ctx.resources.displayMetrics.density
        for (s in states) {
            val frame = FrameLayout(ctx)
            frame.addView(PlayerWidget.views(ctx, s).apply(ctx, frame), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (130 * dp).toInt()))
            column.addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = (16 * dp).toInt() })
        }
        paparazzi.snapshot(column, "widgets")
    }
}
