# Energy calibration set (C10)

The energy score normalises five features by their 5th and 95th percentiles over a fixed set of recordings.
Those percentiles are computed by `./gradlew :library:calibrateEnergy` from the files listed here, and written
to `app/analysis/src/main/resources/com/fidelis/analysis/energy-calibration-v1.json`.

## Status
**Not run yet.** The checked-in constants are provisional (`"provisional": true`): they were set from the
expected feature ranges so the code path and the tests work. Gate 7 does not pass until the set below is
assembled and the tool has been run on it.

## Rules for the set
- **Licences:** only recordings whose licence allows redistribution and commercial use: CC0, CC BY, or public
  domain. Each entry records its source, licence and the licence URL as stated by the source. Nothing under
  NC, ND or SA terms, and nothing whose licence is unstated.
- **Breadth:** at least 60 files, spread across quiet (solo piano, ambient, folk), mid (pop, rock, jazz) and
  loud or dense (electronic, metal, drum and bass), with live and studio recordings, so the 5th and 95th
  percentiles mean something.
- **Lossless originals only** (FLAC, WAV or AIFF as published by the source).
- The set itself is not committed (size); this manifest is, and it fully determines the set.

## Procedure
1. Download each file in the manifest into one folder.
2. `./gradlew :library:calibrateEnergy -Pdir=<folder> -Pout=<file> -Pmanifest=docs/evidence/streaming-dj/calibration-manifest.txt`
   (files not named in the manifest are refused).
3. Replace the provisional constants with the output; the file then says `"provisional": false`.
4. Record the run (date, file count, the constants) in the gate-7 report.

## Manifest
`calibration-manifest.txt`, one file per line: `<file name>  # <source> · <licence> · <licence URL>`.
