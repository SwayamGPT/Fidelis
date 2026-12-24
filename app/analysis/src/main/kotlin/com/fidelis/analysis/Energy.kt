package com.fidelis.analysis

/**
 * Energy (C10, calibration v1): each feature is normalised by fixed percentile ranges,
 * `s_i = clamp((x_i − p5_i) / (p95_i − p5_i), 0, 1)` (loudness range inverted: more dynamic → less sustained
 * energy), and `energy = 100 · Σ wᵢsᵢ / Σ wᵢ` over the features available.
 */
class EnergyCalibration(val version: Int, val provisional: Boolean, val features: Map<String, Feature>) {
    class Feature(val p5: Double, val p95: Double, val weight: Double, val invert: Boolean)

    /** (energy 0–100, share of the total weight that was available) or null when nothing is available. */
    fun energy(values: Map<String, Double?>): Pair<Double, Double>? {
        var num = 0.0; var den = 0.0; var all = 0.0
        for ((name, f) in features) {
            all += f.weight
            val x = values[name] ?: continue
            if (!x.isFinite()) continue
            var s = ((x - f.p5) / (f.p95 - f.p5)).coerceIn(0.0, 1.0)
            if (f.invert) s = 1 - s
            num += f.weight * s; den += f.weight
        }
        return if (den > 0) (100 * num / den) to (den / all) else null
    }

    companion object {
        fun v1(): EnergyCalibration = parse(EnergyCalibration::class.java.getResourceAsStream("energy-calibration-v1.json")!!.bufferedReader().readText())
        fun parse(json: String): EnergyCalibration {
            val m = MiniJson.parse(json) as Map<*, *>
            val fs = (m["features"] as Map<*, *>).entries.associate { (k, v) ->
                val f = v as Map<*, *>
                k as String to Feature((f["p5"] as Number).toDouble(), (f["p95"] as Number).toDouble(), (f["weight"] as Number).toDouble(), f["invert"] == true)
            }
            return EnergyCalibration((m["version"] as Number).toInt(), m["provisional"] == true, fs)
        }
    }
}
