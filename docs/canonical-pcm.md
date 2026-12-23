# Canonical PCM v1

Canonical PCM is how Fidelis decides that two files contain **the same audio**, whatever their
container (FLAC, WAV, AIFF). It is a stable, versioned specification: anyone can implement it from
this page and get byte-identical results. Fidelis' implementation is
`app/codec-flac/src/main/kotlin/com/fidelis/codec/pcm/`.

`pcm_sha256 = SHA-256(header ‖ samples)`. Two files are the same mastering when their
`pcm_sha256` and `pcm_format` are exactly equal and both files are fully verified.

Integrity is not authenticity. An identity proves that the decoded samples are identical; it says
nothing about where the audio came from.

## 1. Format

`pcm_format` = sample rate, channel count, **valid** bits per sample, and the normalised identity
layout. The text form (stored in the library for indexing and display) is derived from the
binary header, which is always authoritative:

```
pcm_format = "v1;rate=" u32 ";ch=" u16 ";bits=" u16 ";layout=" layout
layout     = ("0" | "1" | "2") ":" 8HEXDIG      ; kinds 0-2: the u32 layout value
           | "3" ":" 64HEXDIG                    ; kind 3: the full 32-byte description digest
```

Numbers are decimal without leading zeros; hex is lowercase. Example:
`v1;rate=96000;ch=2;bits=24;layout=1:00000003`.

Limits: 1–32 channels (`MAX_CHANNELS = 32`), 1–32 valid bits, an integer sample rate > 0.
An AIFF 80-bit rate is accepted only if it converts to an integer exactly; it is never rounded.

## 2. Normalised identity layout

`layout_kind` (u8) + `layout_value` (u32). Equivalent layouts produce identical bytes.

| Kind | Name | Value | When |
|---|---|---|---|
| 0 | UNSPECIFIED | 0 | more than 2 channels with no layout information; WAV extensible mask 0 |
| 1 | KNOWN | WAVE speaker mask | conventional mono → `0x4` (FC); conventional stereo → `0x3` (FL\|FR); WAV extensible nonzero mask; AIFF `CHAN` bitmap or a mapped tag |
| 2 | DESCRIBED_UNMAPPED | CoreAudio layout tag | an AIFF `CHAN` layout tag Fidelis cannot map (or whose channel order differs from WAVE order) |
| 3 | DESCRIPTIONS | first 4 bytes of the digest (big-endian) | AIFF `CHAN` with `UseChannelDescriptions` |

**Mask rule (every container):** a nonzero mask may use only the defined speaker bits 0–17, and
`popcount(mask) == channels`. Anything else is malformed.

**Channel order:** samples are hashed in stored order and are never rearranged. For kind 1, the
stored order must be ascending speaker-bit order (FL, FR, FC, LFE, BL, BR, …), which is the WAVE
convention and the CoreAudio `UseChannelBitmap` convention. A CoreAudio tag whose channel order
differs is kind 2, never remapped.

**AIFF `CHAN` tag mapping** to kind 1: `Mono` → FC; `Stereo` → FL|FR; `Quadraphonic` →
FL|FR|BL|BR; `MPEG_5_1_A` → FL|FR|FC|LFE|BL|BR; `MPEG_7_1_C` → FL|FR|FC|LFE|BL|BR|SL|SR.

### Kind 3: the description digest

SHA-256 over, for each channel in stored order, big-endian:

- `label` u32, `flags` u32;
- then, **only when Rectangular (1) or Spherical (2) is set**, the three coordinates, each as its
  IEEE-754 f32 bit pattern with −0 normalised to +0.

Validation: flags other than 1, 2 and 4 are malformed; Rectangular and Spherical together are
malformed; `Meters` (4) without a coordinate flag is malformed; a non-finite meaningful
coordinate is malformed. Unused coordinates are ignored completely (neither validated nor hashed).

Until Fidelis interprets description layouts, kind 3 files never join a mastering variant with
another file.

## 3. Header

Little-endian, fixed order. **32 bytes for kinds 0–2; 64 bytes for kind 3** (the base followed by
the 32-byte description digest). The length is determined by the kind byte alone.

| Offset | Size | Field |
|---|---|---|
| 0 | 4 | magic `"FPCM"` |
| 4 | 2 | version = 1 |
| 6 | 2 | channels |
| 8 | 4 | sample rate |
| 12 | 2 | valid bits |
| 14 | 1 | layout kind (0–3) |
| 15 | 1 | reserved = 0 |
| 16 | 4 | layout value |
| 20 | 4 | reserved = 0 |
| 24 | 8 | frame count |
| 32 | 32 | description digest (kind 3 only) |

## 4. Samples

Each sample is reduced to its **signed integer value at the valid precision**, then serialised.

1. **Remove container padding.** WAV and AIFF store non-byte-aligned samples left-justified, with
   the unused low bits zero:
   - **signed containers** (WAV wider than 8 bits, all AIFF/AIFC including 8-bit, `NONE` and
     `sowt` alike): read the signed container value in its byte order, then arithmetic-shift right
     by `container − valid`;
   - **WAV 8-bit containers** are unsigned offset-binary: read `u` unsigned, logical-shift right by
     `8 − valid`, then subtract `2^(valid−1)`;
   - nonzero padding bits make the file malformed;
   - FLAC has no padding.
2. **Serialise** the value `v` (range `−2^(valid−1) … 2^(valid−1)−1`): sign-extend it to
   `8 × ceil(valid/8)` bits and write it little-endian, two's complement.
3. **Interleave** by frame, channels in stored order.

Data that is not a whole number of frames, or that disagrees with the declared frame count,
makes the file DAMAGED and gives it no identity.

`pcm_md5` (optional) is the FLAC-compatible MD5 of the sample bytes alone. FLAC's own STREAMINFO
MD5 remains an independent check.

## 5. Test vectors

Computed by an independent implementation; `CanonicalPcmTest` checks Fidelis against them.

**V1** — 44100 Hz, 2 ch, 16-bit, kind 1 `0x3`; frames (0, 1), (−1, 32767), (−32768, 2):

```
header 4650434d0100020044ac00001000010003000000000000000300000000000000
sha256 37e5efd36e9b0387777582e00ac859a9aff0f843d4f1466203c1455e92039d4e
```

**V2** — 96000 Hz, 1 ch, 20-bit, kind 1 `0x4`; samples 1, −1, −524288, 524287, 0, serialised as
`010000`, `ffffff`, `0000f8`, `ffff07`, `000000`:

```
header 4650434d01000100007701001400010004000000000000000500000000000000
sha256 94deb23191dd99ca17fb7bf23dfab887068b4553a556af22eb38b580f36edb37
```

**V3** — 48000 Hz, 6 ch, 24-bit, kind 0; one frame −3000, −2000, −1000, 0, 1000, 2000:

```
header 4650434d0100060080bb00001800000000000000000000000100000000000000
sha256 b05507800647f8781bca25e453e41e2b30a78bd55432455663bbae613ac74bb0
```

**V4** — kind 3. Descriptions (label 1, flags 0, unused coordinates) and (label 2, flags 5 =
Rectangular|Meters, x = −0, y = 1.5, z = −2.25); 48000 Hz, 2 ch, 24-bit; one frame (5, −5):

```
description bytes  00000001000000000000000200000005000000003fc00000c0100000
description digest 2f35a984643ed914e06ab10dbfeac7147a05d129d315e478adea4ded7b03ee34
header 4650434d0100020080bb00001800030084a9352f000000000100000000000000
       2f35a984643ed914e06ab10dbfeac7147a05d129d315e478adea4ded7b03ee34
sha256 e4343c2e5665ffeae00ca62d69499d82fc91c6eb497dcdd0a7563524612f7c08
```

**8-bit** — WAV 8-bit `0x00`, `0x80`, `0xFF` → −128, 0, 127. WAV 7-in-8 `0x00`, `0x80`,
`0xFE` → −64, 0, 63; `0x01` is malformed (nonzero padding).
