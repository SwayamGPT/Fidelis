#!/usr/bin/env python3
"""
Reference implementation of Fidelis' analysis PCM conversion (spec C10), used only to make test vectors.
Never shipped. Independent of the Kotlin code: NumPy, written from the specification text.

    python3 tools/analysis-ref/make_vectors.py app/analysis/src/test/resources/vectors

Each vector holds integer input PCM (checked in, generated here from fixed formulas) and the expected
float64 downmix, phase decision, clipping counts and both resampled outputs. Kotlin must match the
resampled outputs within 1e-6 (they are float32) and the downmix within 1e-12.
"""
import json, math, os, sys
import numpy as np

TAPS = 64
BETA = 8.6
CUTOFF = 0.45

def i0(x):
    s, t, q = 1.0, 1.0, x * x / 4.0
    for k in range(1, 61):
        t *= q / (k * k); s += t
    return s

def design(up, inr, outr):
    n = TAPS * up
    fc = CUTOFF * min(inr, outr) / (up * inr)
    k = np.arange(n, dtype=np.float64)
    x = k - (n - 1) / 2.0
    sinc = np.where(x == 0, 1.0, np.sin(np.pi * 2 * fc * x) / np.where(x == 0, 1.0, np.pi * 2 * fc * x))
    r = 2.0 * k / (n - 1) - 1.0
    w = np.array([i0(BETA * math.sqrt(max(0.0, 1.0 - v * v))) for v in r]) / i0(BETA)
    return up * 2 * fc * sinc * w

def resample(x, inr, outr):
    g = math.gcd(inr, outr); up, down = outr // g, inr // g
    h = design(up, inr, outr)
    n_out = (len(x) * up + down - 1) // down
    delay = len(h) // 2
    xp = np.concatenate([np.zeros(TAPS), x, np.zeros(TAPS)])  # zero outside the input
    out = np.empty(n_out, dtype=np.float32)
    for m in range(n_out):
        t = m * down + delay
        p, i0_ = t % up, t // up
        idx = i0_ - np.arange(TAPS)                      # input indices
        out[m] = np.float32(np.dot(h[p + np.arange(TAPS) * up], xp[idx + TAPS]))
    return out

def convert(ints, ch, bits):
    x = ints.reshape(-1, ch).astype(np.float64) / (2.0 ** (bits - 1))
    used = [c for c in range(ch) if not (ch in (6, 8) and c == 3)]   # LFE (index 3) dropped for 5.1 / 7.1
    mono = (x[:, 0] + x[:, 1]) / 2.0 if ch == 2 else x[:, used].mean(axis=1)
    corr = float('nan')
    if ch >= 2:
        a, b = x[:, 0] - x[:, 0].mean(), x[:, 1] - x[:, 1].mean()
        d = math.sqrt(float((a * a).sum() * (b * b).sum()))
        if d > 1e-12: corr = float((a * b).sum() / d)
    anomaly = ch >= 2 and not math.isnan(corr) and corr < -0.5
    onset = (np.abs(x[:, 0]) + np.abs(x[:, 1])) / 2.0 if anomaly else mono
    chroma = x[:, 0] if anomaly else mono
    mx, mn = 2 ** (bits - 1) - 1, -(2 ** (bits - 1))
    clipped = 0
    v = ints.reshape(-1, ch)
    for c in range(ch):
        run, sign = 0, 0
        for s in v[:, c]:
            sg = 1 if s == mx else (-1 if s == mn else 0)
            if sg != 0 and sg == sign: run += 1
            else:
                if run >= 3: clipped += run
                run, sign = (1 if sg != 0 else 0), sg
        if run >= 3: clipped += run
    near = int((np.abs(x) >= 10 ** (-0.1 / 20)).sum())
    return mono, onset, chroma, anomaly, clipped, near

def q(v, bits):
    m = 2 ** (bits - 1)
    return np.clip(np.round(v * (m - 1)), -m, m - 1).astype(np.int64)

def cases():
    def t(rate, secs): return np.arange(int(rate * secs)) / rate
    r = 44100; tt = t(r, 0.2)
    yield "sine_44100_16", r, 2, 16, np.stack([q(0.5 * np.sin(2 * np.pi * 440 * tt), 16), q(0.4 * np.sin(2 * np.pi * 660 * tt), 16)], 1)
    r = 48000; tt = t(r, 0.2)
    ph = 2 * np.pi * (100 * tt + (8000 - 100) / (2 * 0.2) * tt * tt)
    yield "chirp_48000_24", r, 2, 24, np.stack([q(0.6 * np.sin(ph), 24), q(0.6 * np.cos(ph), 24)], 1)
    r = 44100; tt = t(r, 0.2); s = 0.5 * np.sin(2 * np.pi * 220 * tt) + 0.2 * np.sin(2 * np.pi * 1300 * tt)
    yield "phase_inverted_44100_16", r, 2, 16, np.stack([q(s, 16), q(-s, 16)], 1)
    r = 48000; tt = t(r, 0.15)
    chans = [0.3 * np.sin(2 * np.pi * f * tt) for f in (330, 440, 550, 50, 660, 770)]
    chans[3] = 0.9 * np.sin(2 * np.pi * 50 * tt)   # a loud LFE that must not reach the downmix
    yield "surround51_48000_24", r, 6, 24, np.stack([q(c, 24) for c in chans], 1)
    r = 96000; tt = t(r, 0.1)
    yield "sine_96000_32", r, 2, 32, np.stack([q(0.7 * np.sin(2 * np.pi * 1000 * tt), 32), q(0.7 * np.sin(2 * np.pi * 1500 * tt), 32)], 1)
    r = 44100; tt = t(r, 0.1); s = np.clip(1.6 * np.sin(2 * np.pi * 100 * tt), -1.0, 1.0)
    yield "clipped_44100_16", r, 2, 16, np.stack([q(s, 16), q(0.3 * s, 16)], 1)
    r = 22050; tt = t(r, 0.2)
    yield "mono_22050_16", r, 1, 16, q(0.5 * np.sin(2 * np.pi * 300 * tt), 16).reshape(-1, 1)

def main(out):
    os.makedirs(out, exist_ok=True)
    for name, rate, ch, bits, pcm in cases():
        ints = pcm.reshape(-1)
        mono, onset, chroma, anomaly, clipped, near = convert(ints, ch, bits)
        v = {"name": name, "rate": rate, "channels": ch, "bits": bits, "input": [int(i) for i in ints],
             "mono": [float(f) for f in mono], "phase_anomaly": anomaly, "clipped_samples": clipped, "near_full_scale_samples": near,
             "onset_resampled_11025": [float(f) for f in resample(onset, rate, 11025)],
             "chroma_resampled_11025": [float(f) for f in resample(chroma, rate, 11025)],
             "mono_resampled_22050": [float(f) for f in resample(mono, rate, 22050)]}
        with open(os.path.join(out, name + ".json"), "w") as f: json.dump(v, f, separators=(",", ":"))
        print(name, len(ints) // ch, "frames,", "anomaly" if anomaly else "normal", ", clipped", clipped)

if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "vectors")
