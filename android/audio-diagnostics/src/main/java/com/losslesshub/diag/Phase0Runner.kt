package com.losslesshub.diag

import android.content.Context
import android.media.AudioManager
import android.media.AudioTrack
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import com.losslesshub.diag.core.AudioFlingerParser
import com.losslesshub.diag.core.FlacHeader
import com.losslesshub.diag.core.FormatSpec
import com.losslesshub.diag.core.IndicatorAnswer
import com.losslesshub.diag.core.MixerSelection
import com.losslesshub.diag.core.MixerSelector
import com.losslesshub.diag.core.PcmEncoding
import com.losslesshub.diag.core.PlaybackObservation
import com.losslesshub.diag.core.TestResult
import com.losslesshub.diag.core.TestStatus
import com.losslesshub.diag.core.VerificationLevel
import com.losslesshub.diag.core.Verdicts
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

interface RunnerUi {
    fun log(line: String)
    /** Blocks the calling (background) thread until the user answers. */
    fun askIndicator(expectedHz: Int): IndicatorAnswer
}

/** Runs the Phase 0 Android tests. Every public method must be called off the main thread. */
class Phase0Runner(private val ctx: Context, private val ui: RunnerUi, val report: Report) {
    private val am = ctx.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val usb = UsbProbe(ctx)
    /** Once the user denies USB access, stop asking on every test. */
    @Volatile private var usbDenied = false

    // ---------------------------------------------------------------- detection

    fun detect(): Boolean {
        ui.log("Detecting USB DAC…")
        report.setEnvironment(ctx, FlingerProbe.dumpPermissionGranted(ctx))
        val dev = AudioProbe.findUsbOutput(am)
        val offered = dev?.let { AudioProbe.offeredMixers(am, it) } ?: emptyList()
        report.setAudioDevice(dev, offered)
        val usbResult = runCatching { usb.probe(queryClock = false) }.getOrNull()
        usbResult?.let { report.setUsb(it); if (it.device != null && !it.permission) usbDenied = true }
        val r = Verdicts.judgeUsbDetection(dev != null, dev?.productName?.toString(), offered.map { it.candidate })
        report.addResult(r, null)
        logResult(r)
        if (!FlingerProbe.dumpPermissionGranted(ctx)) {
            ui.log("! DUMP permission not granted: framework checks will be INCONCLUSIVE.\n  Run: adb shell pm grant ${ctx.packageName} android.permission.DUMP")
        }
        return dev != null
    }

    // ---------------------------------------------------------------- direct AudioTrack path

    /** The custom-sink candidate: our own AudioTrack with the exact negotiated AudioFormat. */
    fun runDirect(rate: Int, bits: Int) {
        val name = "direct_${bits}_${rate}"
        val source = FormatSpec(rate, PcmEncoding.forSourceBits(bits), 2, bits)
        ui.log("\n▶ $name: direct AudioTrack, ${source}")
        val dev = AudioProbe.findUsbOutput(am) ?: return failNoDevice(name)
        val offered = AudioProbe.offeredMixers(am, dev)
        val selection = MixerSelector.select(source, offered.map { it.candidate })
        val chosen = chosenMixer(selection, offered) ?: return finishUnsupported(name, source, selection)

        val accepted = am.setPreferredMixerAttributes(MEDIA_ATTRS, dev, chosen.raw)
        val readback = AudioProbe.readback(am, dev)
        val fmt = chosen.raw.format
        val playEnc = PcmEncoding.fromAndroid(fmt.encoding) ?: PcmEncoding.PCM_32
        val track = try {
            val minBuf = AudioTrack.getMinBufferSize(fmt.sampleRate, fmt.channelMask, fmt.encoding)
            // getMinBufferSize returns an error code (<0) for formats it dislikes; fall back to ~200 ms.
            val frameBytes = fmt.channelCount * playEnc.containerBits / 8
            val bufBytes = if (minBuf > 0) minBuf * 4 else frameBytes * fmt.sampleRate / 5
            AudioTrack.Builder()
                .setAudioAttributes(MEDIA_ATTRS)
                .setAudioFormat(fmt) // the SAME AudioFormat as the mixer attributes
                .setBufferSizeInBytes(bufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            ui.log("  AudioTrack creation failed: $e")
            am.clearPreferredMixerAttributes(MEDIA_ATTRS, dev)
            report.addResult(TestResult(name, TestStatus.FAIL, VerificationLevel.NONE, listOf("AudioTrack rejected negotiated format: $e")), null)
            return
        }
        track.setPreferredDevice(dev)
        val stop = AtomicBoolean(false)
        val writeError = arrayOfNulls<String>(1)
        val player = Thread({
            val gen = ToneGenerator(fmt.sampleRate, fmt.channelCount, playEnc)
            val buf = ByteBuffer.allocateDirect(gen.bytesPerFrame * 2048)
            track.play()
            val deadline = System.currentTimeMillis() + 90_000
            while (!stop.get() && System.currentTimeMillis() < deadline) {
                val bytes = gen.fill(buf, 2048)
                val w = track.write(buf, bytes, AudioTrack.WRITE_BLOCKING)
                if (w < 0) { writeError[0] = "AudioTrack.write error $w"; break }
            }
            runCatching { track.stop() }
        }, "tone-$name")
        player.start()
        try {
            Thread.sleep(1500)
            val routed = track.routedDevice
            val obs = observe(
                name, source, selection, accepted, readback,
                trackEnc = PcmEncoding.fromAndroid(track.audioFormat), trackRaw = track.audioFormat,
                trackRate = track.sampleRate, routedToUsb = AudioProbe.isUsb(routed),
            )
            val extra = mapOf(
                "path" to "direct-audiotrack",
                "routedDevice" to (routed?.productName?.toString() ?: "null"),
                "writeError" to (writeError[0] ?: ""),
            )
            finish(obs, extra)
        } finally {
            stop.set(true)
            player.join(5000)
            track.release()
            am.clearPreferredMixerAttributes(MEDIA_ATTRS, dev)
        }
    }

    // ---------------------------------------------------------------- Media3 path

    fun runMedia3Wav(rate: Int, bits: Int) {
        val f = File(ctx.cacheDir, "tone_${bits}_${rate}.wav")
        if (!f.exists()) {
            ui.log("  generating ${f.name}…")
            WavWriter.writeTone(f, rate, bits, 2, 10)
        }
        runMedia3("media3_wav_${bits}_${rate}", Uri.fromFile(f), FormatSpec(rate, PcmEncoding.forSourceBits(bits), 2, bits))
    }

    fun runMedia3Flac(uri: Uri) {
        val head = ctx.contentResolver.openInputStream(uri)?.use { s ->
            val b = ByteArray(1 shl 20); var n = 0
            while (n < b.size) { val r = s.read(b, n, b.size - n); if (r < 0) break; n += r }
            b.copyOf(n)
        }
        val info = head?.let { FlacHeader.parse(it) }
        if (info == null) {
            ui.log("  Selected file is not a FLAC with a readable STREAMINFO block")
            return
        }
        ui.log("  FLAC: ${info.bitsPerSample} bit / ${info.sampleRate} Hz / ${info.channels} ch")
        runMedia3("media3_flac_${info.bitsPerSample}_${info.sampleRate}", uri, info.toFormatSpec())
    }

    @OptIn(UnstableApi::class)
    private fun runMedia3(name: String, uri: Uri, source: FormatSpec) {
        ui.log("\n▶ $name: Media3 ExoPlayer, $source")
        val dev = AudioProbe.findUsbOutput(am) ?: return failNoDevice(name)
        val offered = AudioProbe.offeredMixers(am, dev)
        val selection = MixerSelector.select(source, offered.map { it.candidate })
        val chosen = chosenMixer(selection, offered) ?: return finishUnsupported(name, source, selection)
        val accepted = am.setPreferredMixerAttributes(MEDIA_ATTRS, dev, chosen.raw)
        val readback = AudioProbe.readback(am, dev)

        val trackCfg = arrayOfNulls<AudioSink.AudioTrackConfig>(1)
        val inputFmt = arrayOfNulls<String>(1)
        val error = arrayOfNulls<String>(1)
        val started = CountDownLatch(1)
        var player: ExoPlayer? = null
        val listener = object : AnalyticsListener {
            override fun onAudioTrackInitialized(t: AnalyticsListener.EventTime, c: AudioSink.AudioTrackConfig) {
                trackCfg[0] = c; started.countDown()
            }
            override fun onAudioInputFormatChanged(t: AnalyticsListener.EventTime, f: androidx.media3.common.Format,
                                                   d: androidx.media3.exoplayer.DecoderReuseEvaluation?) {
                inputFmt[0] = "${f.sampleMimeType} ${f.sampleRate}Hz ${f.channelCount}ch pcmEncoding=${f.pcmEncoding}"
            }
            override fun onPlayerError(t: AnalyticsListener.EventTime, e: PlaybackException) {
                error[0] = e.toString(); started.countDown()
            }
        }
        onMain {
            player = ExoPlayer.Builder(ctx).build().apply {
                setAudioAttributes(
                    androidx.media3.common.AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                    false,
                )
                setPreferredAudioDevice(dev)
                addAnalyticsListener(listener)
                repeatMode = Player.REPEAT_MODE_ONE
                setMediaItem(MediaItem.fromUri(uri))
                prepare()
                play()
            }
        }
        try {
            started.await(10, TimeUnit.SECONDS)
            Thread.sleep(1500)
            val cfg = trackCfg[0]
            if (cfg == null) ui.log("  Media3 did not report an AudioTrack (${error[0] ?: "timeout"})")
            else ui.log("  Media3 AudioTrack: encoding=${cfg.encoding} rate=${cfg.sampleRate} offload=${cfg.offload}")
            val obs = observe(
                name, source, selection, accepted, readback,
                trackEnc = cfg?.let { PcmEncoding.fromAndroid(it.encoding) },
                trackRaw = cfg?.encoding, trackRate = cfg?.sampleRate,
                routedToUsb = AudioProbe.activePlaybackRoutedToUsb(am),
            )
            finish(obs, mapOf(
                "path" to "media3-exoplayer",
                "media3InputFormat" to (inputFmt[0] ?: ""),
                "media3TrackConfig" to (cfg?.let { "encoding=${it.encoding} rate=${it.sampleRate} channelConfig=${it.channelConfig} offload=${it.offload} tunneling=${it.tunneling} buffer=${it.bufferSize}" } ?: "none"),
                "media3Error" to (error[0] ?: ""),
            ))
        } finally {
            onMain { player?.release() }
            am.clearPreferredMixerAttributes(MEDIA_ATTRS, dev)
        }
    }

    // ---------------------------------------------------------------- shared observation

    private fun observe(
        name: String, source: FormatSpec, selection: MixerSelection, accepted: Boolean,
        readback: AudioProbe.Readback, trackEnc: PcmEncoding?, trackRaw: Int?, trackRate: Int?,
        routedToUsb: Boolean?,
    ): PlaybackObservation {
        val dumpText = if (FlingerProbe.dumpPermissionGranted(ctx)) FlingerProbe.dump() else null
        dumpText?.let { report.saveText("dumpsys_audio_flinger_$name.txt", it) }
        val flinger = dumpText?.let { AudioFlingerParser.parse(it) }

        val (streams, asoundErr) = AsoundProbe.runningStreams()
        streams.forEachIndexed { i, s -> report.saveText("asound_${name}_$i.txt", "${s.path}\n${s.raw}") }
        val running = streams.mapNotNull { it.parsed }.firstOrNull { it.running }

        val clock = if (usbDenied) null else runCatching { usb.probe(queryClock = true) }.getOrNull()
        if (clock != null && !clock.permission) usbDenied = true
        val (devRate, devSrc) = when {
            clock?.currentRate != null -> clock.currentRate to "UAC2 clock GET_CUR"
            running?.momentaryFreqHz != null -> running.momentaryFreqHz to "/proc/asound momentary freq"
            else -> null to null
        }
        ui.log("  framework: ${if (flinger == null) "not observable" else "${flinger.threads.size} output threads parsed"}; " +
            "device rate: ${devRate ?: "unknown"}${devSrc?.let { " ($it)" } ?: ""}" +
            (asoundErr?.let { "; asound: $it" } ?: ""))
        val answer = ui.askIndicator(source.sampleRate)
        report.noteUsbClock(name, clock)
        return PlaybackObservation(
            testName = name, source = source, selection = selection,
            setPreferredReturned = accepted, readbackBitPerfect = readback.bitPerfect, readbackRate = readback.rate,
            trackEncoding = trackEnc, trackRawEncoding = trackRaw, trackSampleRate = trackRate,
            routedToUsb = routedToUsb, flinger = flinger,
            deviceRate = devRate, deviceRateSource = devSrc, wireBits = running?.wireBits,
            indicator = answer,
        )
    }

    private fun finish(o: PlaybackObservation, extra: Map<String, String>) {
        val r = Verdicts.judgePlayback(o)
        report.addResult(r, o, extra)
        logResult(r)
    }

    private fun finishUnsupported(name: String, source: FormatSpec, s: MixerSelection) {
        val r = Verdicts.judgePlayback(PlaybackObservation(name, source, s, null, null, null, null, null, null,
            null, null, null, null, null, IndicatorAnswer.NOT_ASKED))
        report.addResult(r, null)
        logResult(r)
    }

    private fun failNoDevice(name: String) {
        val r = TestResult(name, TestStatus.FAIL, VerificationLevel.NONE, listOf("USB DAC not connected"))
        report.addResult(r, null); logResult(r)
    }

    private fun chosenMixer(s: MixerSelection, offered: List<OfferedMixer>): OfferedMixer? {
        val c = when (s) {
            is MixerSelection.Exact -> s.candidate
            is MixerSelection.LosslessWidening -> s.candidate
            is MixerSelection.None -> return null
        }
        return offered.first { it.candidate == c }
    }

    private fun logResult(r: TestResult) {
        ui.log("  ${r.status} [${r.level}] ${r.name}")
        r.reasons.forEach { ui.log("   · $it") }
    }

    private fun onMain(block: () -> Unit) {
        val l = CountDownLatch(1)
        main.post { try { block() } finally { l.countDown() } }
        l.await(10, TimeUnit.SECONDS)
    }
}
