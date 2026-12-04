package com.fidelis.spotifyremote

import android.app.Activity
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** One screen: track URI, "Run D1", live log. The report lands in the app's external files dir. */
class MainActivity : Activity() {
    private lateinit var logView: TextView
    @Volatile private var running = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val track = EditText(this).apply { setText("spotify:track:4uLU6hMCjMI75M1A2tKUQC"); setSingleLine() }
        logView = TextView(this).apply { setTextIsSelectable(true); textSize = 13f }
        val run = Button(this).apply { text = "Run D1" }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(TextView(this@MainActivity).apply {
                text = "Spotify App Remote spike (D1). Spotify must be installed and logged in (Premium). " +
                    "Client id ${if (BuildConfig.SPOTIFY_CLIENT_ID.isBlank()) "NOT SET" else "set"}, redirect ${BuildConfig.SPOTIFY_REDIRECT_URI}."
            })
            addView(track, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(run)
            addView(ScrollView(this@MainActivity).apply { addView(logView) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        setContentView(root)
        run.setOnClickListener {
            if (running) return@setOnClickListener
            running = true
            logView.text = ""
            val uri = track.text.toString().trim()
            Thread({
                val r = D1Runner(applicationContext, BuildConfig.SPOTIFY_CLIENT_ID, BuildConfig.SPOTIFY_REDIRECT_URI, uri, ::log)
                val v = try { r.run() } catch (t: Throwable) { log("crash: $t"); Verdict.FAIL }
                val f = r.writeReport(getExternalFilesDir(null) ?: filesDir)
                log("D1 $v\nReport: ${f.absolutePath}\n(adb pull ${f.absolutePath})")
                running = false
            }, "d1").start()
        }
    }

    private fun log(s: String) = runOnUiThread { logView.append(s + "\n") }
}
