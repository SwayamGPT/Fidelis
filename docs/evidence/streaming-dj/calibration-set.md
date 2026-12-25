# Energy calibration set (C10)

The energy score normalises five features by their 5th and 95th percentiles over a fixed set of recordings.
Those percentiles are computed by `./gradlew :library:calibrateEnergy` from the files listed here, and written
to `app/analysis/src/main/resources/com/fidelis/analysis/energy-calibration-v1.json`.

## Status
**Run and frozen (calibration v1, 2026-12-25).** The *Energy calibration* workflow (run 51711275610) built the
set with `tools/analysis-ref/build_calibration_set.py` and ran the tool on it: 79 files selected, 78 analysed
(one did not decode), from 79 Internet Archive items: 34 CC0, 23 public domain, 22 CC BY, across ten genres
(classical, jazz, electronic, rock, folk, ambient, metal, hip hop, blues, pop). The constants in
`energy-calibration-v1.json` (`"provisional": false`) are that output, unedited.

How the builder applies the rules: each item's licence URL is checked **twice** (the search result and the
item's own metadata must agree) and must be exactly `creativecommons.org/licenses/by/…`,
`…/publicdomain/zero/…` or `…/publicdomain/mark/…`; anything with NC, ND or SA, or no licence, is skipped. Only
the item's original FLAC files are taken, one per item, MD5-checked against the Archive's listing. The selection
is sorted and deterministic; rerunning it rebuilds the same set while the items are unchanged.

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
1. Download each file in the manifest into one folder (or run the *Energy calibration* workflow, which builds
   the set from scratch).
2. `./gradlew :library:calibrateEnergy -Pdir=<folder> -Pout=<file> -Pmanifest=docs/evidence/streaming-dj/calibration-manifest.txt`
   (files not named in the manifest are refused).
3. Replace the provisional constants with the output; the file then says `"provisional": false`.
4. Record the run (date, file count, the constants) in the gate-7 report.

## Manifest
`calibration-manifest.txt`, one file per line: `<file name>  # <source> · <licence> · <licence URL> · <md5> · <genre>`.
