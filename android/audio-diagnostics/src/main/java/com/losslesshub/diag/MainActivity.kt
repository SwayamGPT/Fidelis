package com.losslesshub.diag

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import com.losslesshub.diag.core.IndicatorAnswer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

class MainActivity : Activity(), RunnerUi {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var runner: Phase0Runner
    private val buttons = mutableListOf<Button>()

    private val formats = listOf(44_100 to 16, 96_000 to 24, 192_000 to 24)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runner = Phase0Runner(applicationContext, this, Report(applicationContext))

        val pad = (16 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        col.addView(TextView(this).apply {
            text = "Lossless Hub · Phase 0 audio diagnostics\n\n" +
                "⚠ Take the IEMs out or turn the DAC volume down first. Test tones are quiet (-30 dBFS), " +
                "but in bit-perfect mode the phone's volume keys stop working and only the DAC's volume applies.\n"
        })
        fun button(label: String, action: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { runInBackground(action) }
            buttons += this
            col.addView(this)
        }
        button("1 · Detect DAC + mixer formats") { runner.detect() }
        button("2 · Direct AudioTrack tests (16/44.1 · 24/96 · 24/192)") {
            formats.forEach { (rate, bits) -> runner.runDirect(rate, bits) }
        }
        button("3 · Media3 tests with generated WAV tones") {
            formats.forEach { (rate, bits) -> runner.runMedia3Wav(rate, bits) }
        }
        Button(this).apply {
            text = "4 · Media3 test with one of my FLAC files…"
            isAllCaps = false
            setOnClickListener {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE); type = "audio/*"
                }, PICK_FLAC)
            }
            buttons += this
            col.addView(this)
        }
        Button(this).apply {
            text = "Share report.json"
            isAllCaps = false
            setOnClickListener { shareReport() }
            col.addView(this)
        }
        logView = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 11f; setTextIsSelectable(true) }
        col.addView(logView)
        scroll = ScrollView(this).apply { addView(col) }
        setContentView(scroll)
        log("Report folder: ${runner.report.dir.absolutePath}")
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri: Uri = data?.data ?: return
        if (requestCode == PICK_FLAC && resultCode == RESULT_OK) runInBackground { runner.runMedia3Flac(uri) }
    }

    private fun runInBackground(action: () -> Unit) {
        setButtonsEnabled(false)
        worker.execute {
            try { action() } catch (t: Throwable) { log("ERROR: $t") }
            finally { runOnUiThread { setButtonsEnabled(true) }; log("— done. Report: ${runner.report.file.absolutePath}") }
        }
    }

    private fun setButtonsEnabled(on: Boolean) = buttons.forEach { it.isEnabled = on }

    override fun log(line: String) {
        runOnUiThread {
            logView.append(line + "\n")
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    override fun askIndicator(expectedHz: Int): IndicatorAnswer {
        val latch = CountDownLatch(1)
        var answer = IndicatorAnswer.NOT_ASKED
        val khz = if (expectedHz % 1000 == 0) "${expectedHz / 1000}" else "%.1f".format(expectedHz / 1000.0)
        val options = arrayOf(
            "Yes: it shows $khz kHz (or its colour for $khz kHz)",
            "No: it shows a different rate",
            "My DAC has no sample-rate indicator",
            "Skip",
        )
        runOnUiThread {
            AlertDialog.Builder(this)
                .setTitle("A tone is playing. Look at your DAC")
                .setItems(options) { _, which ->
                    answer = when (which) {
                        0 -> IndicatorAnswer.MATCHES
                        1 -> IndicatorAnswer.DOES_NOT_MATCH
                        2 -> IndicatorAnswer.NO_INDICATOR
                        else -> IndicatorAnswer.NOT_ASKED
                    }
                    latch.countDown()
                }
                .setOnCancelListener { latch.countDown() }
                .show()
        }
        latch.await()
        return answer
    }

    private fun shareReport() {
        val f = runner.report.file
        if (!f.exists()) { log("No report yet: run test 1 first"); return }
        val uri = FileProvider.getUriForFile(this, "com.losslesshub.diag.files", f)
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, "Share Phase 0 report"))
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    companion object { private const val PICK_FLAC = 42 }
}
