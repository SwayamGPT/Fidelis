package com.losslesshub.diag

import android.content.Context
import android.media.AudioDeviceInfo
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.MediaLibraryInfo
import androidx.media3.common.util.UnstableApi
import com.losslesshub.diag.core.MixerSelection
import com.losslesshub.diag.core.PlaybackObservation
import com.losslesshub.diag.core.TestResult
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Machine-readable Phase 0 report. Written after every step to
 * Android/data/com.losslesshub.diag/files/phase0/<session>/report.json
 */
@OptIn(UnstableApi::class)
class Report(ctx: Context) {
    private val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
    val dir: File = File(ctx.getExternalFilesDir(null), "phase0/$stamp").apply { mkdirs() }
    val file: File get() = File(dir, "report.json")

    private val root = JSONObject().apply {
        put("schema", "lossless-hub/phase0-android/1")
        put("generatedAt", iso(Date()))
        put("app", JSONObject().put("version", "0.1.0-phase0").put("media3", MediaLibraryInfo.VERSION))
        put("tests", JSONArray())
    }
    private val usbClockNotes = JSONObject()

    @Synchronized fun setEnvironment(ctx: Context, dumpGranted: Boolean) {
        root.put("environment", JSONObject()
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .put("device", Build.DEVICE)
            .put("androidRelease", Build.VERSION.RELEASE)
            .put("sdkInt", Build.VERSION.SDK_INT)
            .put("securityPatch", Build.VERSION.SECURITY_PATCH)
            .put("buildDisplay", Build.DISPLAY)
            .put("buildFingerprint", Build.FINGERPRINT)
            .put("dumpPermissionGranted", dumpGranted)
            .put("testDate", iso(Date())))
        save()
    }

    @Synchronized fun setAudioDevice(dev: AudioDeviceInfo?, offered: List<OfferedMixer>) {
        root.put("audioDevice", if (dev == null) JSONObject.NULL else JSONObject()
            .put("productName", dev.productName?.toString())
            .put("type", dev.type)
            .put("id", dev.id)
            .put("address", dev.address)
            .put("sampleRates", JSONArray(dev.sampleRates.toList()))
            .put("encodings", JSONArray(dev.encodings.toList()))
            .put("channelCounts", JSONArray(dev.channelCounts.toList())))
        root.put("mixerAttributes", JSONArray(offered.map { o ->
            val c = o.candidate
            JSONObject().put("sampleRate", c.sampleRate).put("encoding", c.encoding?.name ?: "raw:${c.rawEncoding}")
                .put("channelMask", c.channelMask).put("channelCount", c.channelCount).put("bitPerfect", c.bitPerfect)
        }))
        save()
    }

    @Synchronized fun setUsb(r: UsbProbe.Result) {
        val d = r.device
        root.put("usb", JSONObject()
            .put("vendorId", d?.vendorId?.let { "0x%04x".format(it) })
            .put("productId", d?.productId?.let { "0x%04x".format(it) })
            .put("manufacturerName", d?.manufacturerName)
            .put("productName", d?.productName)
            .put("usbVersion", d?.version)
            .put("permission", r.permission)
            .put("uacVersion", r.info?.uacVersion)
            .put("clockSourceIds", JSONArray(r.info?.clockSourceIds ?: emptyList<Int>()))
            .put("streamingFormats", JSONArray(r.info?.streamingFormats?.map {
                JSONObject().put("interface", it.interfaceNumber).put("alt", it.alternate).put("uac", it.uacVersion)
                    .put("subslotBytes", it.subslotBytes).put("bitResolution", it.bitResolution)
                    .put("channels", it.channels).put("uac1Rates", JSONArray(it.uac1Rates))
            } ?: emptyList<JSONObject>()))
            .put("rawDescriptorsHex", r.rawDescriptors?.joinToString("") { "%02x".format(it) })
            .put("notes", JSONArray(r.notes)))
        save()
    }

    @Synchronized fun noteUsbClock(test: String, r: UsbProbe.Result?) {
        usbClockNotes.put(test, JSONObject()
            .put("currentRate", r?.currentRate)
            .put("rateRanges", JSONArray(r?.rateRanges?.map { "${it.first}-${it.last}" } ?: emptyList<String>()))
            .put("notes", JSONArray(r?.notes ?: listOf("probe failed"))))
        root.put("usbClockQueries", usbClockNotes)
        save()
    }

    @Synchronized fun addResult(r: TestResult, o: PlaybackObservation?, extra: Map<String, String> = emptyMap()) {
        val t = JSONObject()
            .put("name", r.name).put("status", r.status.name).put("verificationLevel", r.level.name)
            .put("reasons", JSONArray(r.reasons)).put("finishedAt", iso(Date()))
        extra.forEach { (k, v) -> t.put(k, v) }
        if (o != null) {
            t.put("source", o.source.toString())
            t.put("selection", when (val s = o.selection) {
                is MixerSelection.Exact -> "exact ${s.candidate.encoding}@${s.candidate.sampleRate}"
                is MixerSelection.LosslessWidening -> "widening ${s.candidate.encoding}@${s.candidate.sampleRate}"
                is MixerSelection.None -> "none: ${s.reason}"
            })
            t.put("setPreferredReturned", o.setPreferredReturned)
            t.put("readbackBitPerfect", o.readbackBitPerfect).put("readbackRate", o.readbackRate)
            t.put("trackEncoding", o.trackEncoding?.name ?: o.trackRawEncoding?.let { "raw:$it" })
            t.put("trackSampleRate", o.trackSampleRate).put("routedToUsb", o.routedToUsb)
            t.put("deviceRate", o.deviceRate).put("deviceRateSource", o.deviceRateSource).put("wireBits", o.wireBits)
            t.put("indicatorAnswer", o.indicator.name)
            t.put("flingerAvailable", o.flinger != null)
            t.put("flingerThreads", JSONArray(o.flinger?.threads?.map {
                JSONObject().put("name", it.name).put("type", it.typeName).put("sampleRate", it.sampleRate)
                    .put("halFormat", it.halFormat).put("standby", it.standby).put("devices", it.outputDevices)
            } ?: emptyList<JSONObject>()))
        }
        val tests = root.getJSONArray("tests")
        // Re-running a test replaces its previous entry.
        for (i in tests.length() - 1 downTo 0) if (tests.getJSONObject(i).getString("name") == r.name) tests.remove(i)
        tests.put(t)
        root.put("summary", JSONObject().also { s ->
            for (i in 0 until tests.length()) tests.getJSONObject(i).let { s.put(it.getString("name"), it.getString("status") + "/" + it.getString("verificationLevel")) }
        })
        save()
    }

    @Synchronized fun saveText(name: String, text: String) {
        File(dir, name).writeText(text)
    }

    @Synchronized fun save() {
        file.writeText(root.toString(2))
    }

    private fun iso(d: Date) = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
        .apply { timeZone = TimeZone.getDefault() }.format(d)
}
