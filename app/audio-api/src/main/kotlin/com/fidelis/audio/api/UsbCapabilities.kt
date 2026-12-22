package com.fidelis.audio.api

import java.security.MessageDigest

/** Live answers from the device (UAC2 control requests); supplied by the platform, faked in tests. */
interface UsbClockQuery {
    /** GET_CUR on a clock selector: the 1-based input pin in use. */
    fun selectorInput(selectorId: Int): Int? = null
    /** GET RANGE on a clock source's sampling-frequency control. */
    fun ranges(clockId: Int): List<IntRange>? = null
    /** GET_CUR on a clock source's validity control (null = not readable). */
    fun valid(clockId: Int): Boolean? = null
}

/**
 * One real combination a DAC offers: an alternate setting with its endpoint, sample format, the
 * rates its clock supports and how the stream is clocked. Rates are ranges (a discrete rate is
 * n..n). [unsupported] explains why Fidelis will not use it.
 */
enum class FeedbackKind { NONE, EXPLICIT, IMPLICIT }

data class UsbAudioCapability(
    val interfaceNumber: Int,
    val alternate: Int,
    val uacVersion: Int,
    val endpointAddress: Int,
    val endpointMaxBytes: Int,
    val endpointInterval: Int,
    val syncType: SyncType,
    val feedbackEndpoint: Int?,
    val feedbackMaxBytes: Int?,
    val feedbackInterval: Int?,
    val subslotBytes: Int,
    val bitResolution: Int,
    val channels: Int,
    val rates: List<IntRange>,
    val terminalId: Int?,
    /** Clock entities from the terminal to the source in use (selectors, multipliers, source). */
    val clockPath: List<Int>,
    val clockSourceId: Int?,
    val unsupported: String? = null,
    /** How an asynchronous endpoint learns the DAC's clock: an explicit feedback endpoint, or an
     *  implicit-feedback IN data endpoint on [feedbackInterface]/[feedbackAlternate]. */
    val feedbackKind: FeedbackKind = if (feedbackEndpoint != null) FeedbackKind.EXPLICIT else FeedbackKind.NONE,
    val feedbackInterface: Int? = null,
    val feedbackAlternate: Int? = null,
    /** Implicit feedback: bytes per frame on the IN endpoint. */
    val feedbackFrameBytes: Int? = null,
    /** This alt setting carries raw data (native DSD) rather than PCM. */
    val rawData: Boolean = false,
) {
    fun supports(rate: Int) = rates.any { rate in it }
    /** The Android/Fidelis container encoding for this subslot (samples MSB-aligned, little-endian). */
    val encoding: PcmEncoding? get() = when (subslotBytes) { 2 -> PcmEncoding.PCM_16; 3 -> PcmEncoding.PCM_24_PACKED; 4 -> PcmEncoding.PCM_32; else -> null }
    val frameBytes get() = subslotBytes * channels
    val label get() = "alt $alternate · $bitResolution-bit in ${subslotBytes * 8} · ${channels}ch · ${syncType.name.lowercase()}"
}

object UsbCapabilities {
    /** Every alternate setting as a capability; unusable ones carry the reason. */
    fun discover(d: UsbAudioDescription, clock: UsbClockQuery? = null): List<UsbAudioCapability> = d.altSettings.mapNotNull { a ->
        val ep = a.dataEndpoint ?: return@mapNotNull null
        val fb = a.feedbackEndpoint
        // Implicit feedback: an asynchronous OUT endpoint without its own feedback endpoint follows
        // the frame counts of an IN data endpoint (usage "implicit feedback data", or bSynchAddress)
        // on another streaming interface.
        val implicit = if (ep.syncType == SyncType.ASYNC && fb == null) d.altSettings.firstOrNull { o ->
            o.interfaceNumber != a.interfaceNumber && o.endpoints.any { e -> e.isIn && e.isIsochronous && e.usage != 1 &&
                (e.usage == 2 || (ep.synchAddress != 0 && e.address == ep.synchAddress)) }
        } else null
        val implicitEp = implicit?.endpoints?.first { e -> e.isIn && e.isIsochronous && e.usage != 1 }
        val terminal = d.terminals.firstOrNull { it.id == a.terminalLink }
        var reason: String? = null
        // Clock: follow the terminal's clock through selectors and multipliers to a source.
        val path = mutableListOf<Int>()
        var sourceId: Int? = null
        if (a.uacVersion == 2) {
            var id = terminal?.clockId
            var guard = 0
            while (id != null && guard++ < 8) {
                path += id
                val src = d.clockSources.firstOrNull { it.id == id }
                if (src != null) { sourceId = src.id; break }
                val sel = d.clockSelectors.firstOrNull { it.id == id }
                val mul = d.clockMultipliers.firstOrNull { it.id == id }
                id = when {
                    sel != null -> sel.inputs.getOrNull(((clock?.selectorInput(sel.id) ?: 1) - 1).coerceAtLeast(0))
                    mul != null -> mul.source
                    else -> null
                }
            }
            if (sourceId == null) reason = "no clock source found for terminal ${a.terminalLink}"
            else if (clock?.valid(sourceId) == false) reason = "clock $sourceId reports it is not valid"
        }
        val rates: List<IntRange> = when {
            a.uacVersion == 1 -> a.uac1Rates.map { it..it } + listOfNotNull(a.uac1RateRange)
            sourceId != null -> clock?.ranges(sourceId).orEmpty()
            else -> emptyList()
        }
        reason = reason ?: when {
            !a.pcm && a.rawData -> "raw data (native DSD) setting: not used for PCM"
            !a.pcm -> "not PCM"
            a.formatType != null && a.formatType != 1 -> "format type ${a.formatType} (only Type I PCM)"
            a.subslotBytes == null || a.bitResolution == null || a.channels == null -> "incomplete format descriptor"
            a.subslotBytes !in 2..4 -> "unsupported subslot ${a.subslotBytes} bytes"
            a.bitResolution!! > a.subslotBytes!! * 8 -> "bit resolution ${a.bitResolution} exceeds subslot"
            ep.syncType == SyncType.ASYNC && fb == null && implicitEp == null -> "asynchronous endpoint without a feedback endpoint"
            implicit != null && (implicit.subslotBytes == null || implicit.channels == null) -> "implicit-feedback endpoint has no usable format"
            rates.isEmpty() -> "sample rates unknown"
            else -> null
        }
        val fbEp = fb ?: implicitEp
        UsbAudioCapability(a.interfaceNumber, a.alternate, a.uacVersion, ep.address, ep.maxBytes, ep.interval, ep.syncType,
            fbEp?.address, fbEp?.maxBytes, fbEp?.interval, a.subslotBytes ?: 0, a.bitResolution ?: 0, a.channels ?: 0, rates,
            terminal?.id, path, sourceId, reason,
            feedbackKind = when { fb != null -> FeedbackKind.EXPLICIT; implicitEp != null -> FeedbackKind.IMPLICIT; else -> FeedbackKind.NONE },
            feedbackInterface = implicit?.interfaceNumber, feedbackAlternate = implicit?.alternate,
            feedbackFrameBytes = implicit?.let { (it.subslotBytes ?: 0) * (it.channels ?: 0) }, rawData = a.rawData)
    }
}

/** What the chooser picked, and why: always explainable in diagnostics. */
data class UsbChoice(
    val capability: UsbAudioCapability?,
    /** The source's valid bits, carried MSB-aligned in the subslot (zero padding below). */
    val validBits: Int,
    val zeroPadded: Boolean,
    val explanation: List<String>,
    /** A mono source on a stereo-only DAC: each sample is sent on both channels (lossless). */
    val duplicateMono: Boolean = false,
) {
    val ok get() = capability != null
}

object UsbFormatChooser {
    /**
     * Picks the alt setting for a source: exact bit resolution first, else the smallest wider one
     * (lossless zero padding). Never a different rate or channel count, and never fewer bits.
     */
    fun choose(caps: List<UsbAudioCapability>, rate: Int, bits: Int, channels: Int): UsbChoice {
        val why = mutableListOf<String>()
        caps.filter { it.unsupported != null }.forEach { why += "${it.label}: skipped (${it.unsupported})" }
        val usable = caps.filter { it.unsupported == null && it.encoding != null }
        var ch = usable.filter { it.channels == channels }
        var dup = false
        if (ch.isEmpty() && channels == 1) { ch = usable.filter { it.channels == 2 }; dup = ch.isNotEmpty() }
        if (ch.isEmpty()) return UsbChoice(null, bits, false, why + "no setting with $channels channels" +
            if (channels > 2) " (Fidelis does not downmix: that would change the samples)" else "")
        val rt = ch.filter { it.supports(rate) }
        if (rt.isEmpty()) return UsbChoice(null, bits, false, why + "the DAC does not offer $rate Hz (Fidelis never resamples on this path)")
        val wide = rt.filter { it.bitResolution >= bits }
        if (wide.isEmpty()) return UsbChoice(null, bits, false, why + "no setting carries $bits bits without truncation")
        val pick = wide.minWith(compareBy<UsbAudioCapability> { it.bitResolution != bits }.thenBy { it.bitResolution }.thenBy { it.subslotBytes }.thenBy { it.alternate })
        val padded = pick.bitResolution > bits || pick.subslotBytes * 8 > bits
        why += "chose ${pick.label} for $bits-bit / $rate Hz" + (if (padded) " ($bits valid bits, MSB-aligned, zero padding)" else " (exact)") +
            if (dup) "; mono sent identically on both channels" else ""
        return UsbChoice(pick, bits, padded, why, dup)
    }
}

/**
 * Isochronous scheduling arithmetic, mirrored by the native engine: frames per packet from the
 * service interval with a fractional accumulator (synchronous/adaptive), and feedback decoding
 * (asynchronous). Kept here so it is unit-tested on the JVM.
 */
class IsoSchedule(val rate: Int, val serviceIntervalUs: Int) {
    private val num = rate.toLong() * serviceIntervalUs   // frames per packet = num / 1e6
    private var acc = 0L
    /** Frames for the next packet (nominal clock). */
    fun nextFrames(): Int { acc += num; val n = acc / 1_000_000; acc -= n * 1_000_000; return n.toInt() }
    val packetsPerSecond get() = 1_000_000 / serviceIntervalUs
    /** Packets in one URB of about [targetUs] microseconds (at least 1). */
    fun packetsPerUrb(targetUs: Int = 8000) = (targetUs / serviceIntervalUs).coerceAtLeast(1)
}

object UsbFeedback {
    /**
     * Decodes an explicit-feedback value into frames per *data* service interval.
     * Full speed: 3 bytes, 10.14 frames per 1 ms frame. High speed: 4 bytes, 16.16 frames per
     * 125 µs microframe. The format comes from the bus speed (and a profile quirk only), never
     * from guessing at the number. Returns null when the value is malformed or implausible
     * (outside ±2 % of [rate]).
     */
    fun decode(bytes: ByteArray, len: Int, highSpeed: Boolean, rate: Int, dataServiceUs: Int, quirk1616AtFullSpeed: Boolean = false): Double? {
        val perUnit: Double = when {
            highSpeed -> { if (len < 4) return null; UsbAudioDescriptors.le32(bytes, 0).toLong().and(0xFFFFFFFFL) / 65536.0 }
            quirk1616AtFullSpeed -> { if (len < 4) return null; UsbAudioDescriptors.le32(bytes, 0).toLong().and(0xFFFFFFFFL) / 65536.0 }
            else -> { if (len < 3) return null; ((bytes[0].toInt() and 0xFF) or ((bytes[1].toInt() and 0xFF) shl 8) or ((bytes[2].toInt() and 0xFF) shl 16)) / 16384.0 }
        }
        val unitUs = if (highSpeed) 125.0 else 1000.0
        val framesPerInterval = perUnit * (dataServiceUs / unitUs)
        val nominal = rate * dataServiceUs / 1_000_000.0
        return framesPerInterval.takeIf { nominal > 0 && kotlin.math.abs(it - nominal) <= nominal * 0.02 }
    }
}

/**
 * Known per-DAC quirks, applied only when the descriptor fingerprint matches (VID/PID alone is
 * never trusted: firmware revisions change descriptors).
 */
data class DacProfile(
    val schemaVersion: Int,
    val vendorId: Int,
    val productId: Int,
    val bcdDevice: Int?,
    /** SHA-256 (hex) of the raw descriptors this profile was validated against. */
    val fingerprint: String,
    val name: String,
    val feedback1616AtFullSpeed: Boolean = false,
    val forceAlternate: Int? = null,
    val volumeOffsetDb: Double? = null,
    val notes: String = "",
    /** Direct USB confirmed working on real hardware (eligible for default-on). */
    val confirmed: Boolean = false,
    /** DoP playback was verified on this identity (descriptors never announce DoP). */
    val dop: Boolean = false,
) {
    companion object {
        const val SCHEMA = 1
        fun fingerprint(raw: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it) }
        /** Profiles bundled with the app. Confirmed only after listening tests on real hardware. */
        val BUILT_IN: List<DacProfile> = listOf(
            DacProfile(SCHEMA, 0x06cb, 0x1595, 0x0001,
                "389795def1e0836d59b8aecc4bb9ca844192401b1ff99c65993f3fcf77d38d6f",
                "Headphone Zone x ddHiFi DAC",
                notes = "UAC2, high speed, synchronous ISO OUT (no feedback), 16/24/32-bit; 44.1-384 kHz without 88.2/176.4. " +
                    "usbfs probe passed on OnePlus CPH2805, Android 16.",
                confirmed = false),
        )
        fun match(profiles: List<DacProfile>, vid: Int, pid: Int, raw: ByteArray): DacProfile? {
            val fp = fingerprint(raw)
            return profiles.firstOrNull { it.schemaVersion <= SCHEMA && it.vendorId == vid && it.productId == pid && it.fingerprint == fp }
        }
    }
}


enum class NativeDsdEncoding { U32_LE, U32_BE }

/**
 * Native DSD only for exact identities (VID:PID + alt setting + firmware), never inferred from
 * PCM support or product names. Entries come from certified hardware results; the table starts
 * empty. A DAC not in it gets DoP (if enabled for it) or PCM conversion.
 */
data class NativeDsdIdentity(val vendorId: Int, val productId: Int, val alternate: Int, val bcdDevice: Int?, val encoding: NativeDsdEncoding) {
    companion object {
        val KNOWN: List<NativeDsdIdentity> = emptyList()
        fun match(table: List<NativeDsdIdentity>, vid: Int, pid: Int, alt: Int, bcd: Int?): NativeDsdIdentity? =
            table.firstOrNull { it.vendorId == vid && it.productId == pid && it.alternate == alt && (it.bcdDevice == null || it.bcdDevice == bcd) }
    }
}
