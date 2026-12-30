"""A short test album for the UI smoke test: two 20-second tones as 16-bit/44.1 kHz WAV files."""
import math, os, struct, sys, wave

root = sys.argv[1]
d = os.path.join(root, "Test Artist", "Test Album")
os.makedirs(d, exist_ok=True)
for n in (1, 2):
    with wave.open(os.path.join(d, f"0{n} Tone {n}.wav"), "wb") as w:
        w.setnchannels(2); w.setsampwidth(2); w.setframerate(44100)
        frames = bytearray()
        for i in range(44100 * 20):
            v = int(8000 * math.sin(i * 2 * math.pi * 440 * n / 44100))
            frames += struct.pack("<hh", v, v)
        w.writeframes(bytes(frames))
print(d)
