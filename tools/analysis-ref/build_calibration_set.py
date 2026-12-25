#!/usr/bin/env python3
"""
Builds the energy calibration set (C10) from the Internet Archive: lossless (FLAC) originals whose item licence
is CC0, CC BY or public domain ONLY (checked on each item's own licenseurl, exact path; never NC, ND or SA, never
unstated). Spread across genres. Deterministic: items sorted by identifier, one file per item.

    python3 tools/analysis-ref/build_calibration_set.py <out dir> <manifest.txt>

The manifest records, per file: archive.org identifier, file name, MD5, licence and licence URL.
"""
import hashlib, json, os, re, sys, urllib.parse, urllib.request

UA = {"User-Agent": "Fidelis-calibration (+https://github.com/SwayamGPT/Fidelis)"}
GENRES = ["classical", "jazz", "electronic", "rock", "folk", "ambient", "metal", "hip hop", "blues", "pop"]
PER_GENRE = 8
MAX_BYTES = 120 << 20

def ok_licence(url):
    if not url: return None
    u = url.strip().lower().replace("http://", "https://").rstrip("/")
    m = re.search(r"creativecommons\.org/(licenses|publicdomain)/([a-z\-]+)", u)
    if not m: return None
    kind, name = m.group(1), m.group(2)
    if kind == "publicdomain" and name in ("zero", "mark"): return "CC0" if name == "zero" else "Public domain"
    if kind == "licenses" and name == "by": return "CC BY"
    return None   # by-sa, by-nc, by-nd, ... are excluded

def get(url):
    with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=60) as r: return r.read()

def main(out, manifest):
    os.makedirs(out, exist_ok=True)
    lines, seen = [], set()
    for g in GENRES:
        q = f'mediatype:audio AND format:FLAC AND subject:("{g}") AND licenseurl:*creativecommons.org*'
        url = "https://archive.org/advancedsearch.php?" + urllib.parse.urlencode(
            [("q", q), ("fl[]", "identifier"), ("fl[]", "licenseurl"), ("rows", "300"), ("output", "json"), ("sort[]", "identifier asc")])
        docs = json.loads(get(url))["response"]["docs"]
        taken = 0
        for d in docs:
            if taken >= PER_GENRE: break
            ident = d["identifier"]; lic = ok_licence(d.get("licenseurl") if isinstance(d.get("licenseurl"), str) else (d.get("licenseurl") or [None])[0])
            if not lic or ident in seen: continue
            meta = json.loads(get(f"https://archive.org/metadata/{urllib.parse.quote(ident)}"))
            lic2 = ok_licence(meta.get("metadata", {}).get("licenseurl"))
            if lic2 != lic: continue   # the item's own metadata must agree
            files = sorted([f for f in meta.get("files", []) if f.get("source") == "original" and f.get("name", "").lower().endswith(".flac")
                            and 1 << 20 < int(f.get("size", 0)) < MAX_BYTES], key=lambda f: f["name"])
            if not files: continue
            f = files[0]
            local = re.sub(r"[^A-Za-z0-9._-]", "_", f"{ident}__{f['name'].split('/')[-1]}")
            data = get(f"https://archive.org/download/{urllib.parse.quote(ident)}/{urllib.parse.quote(f['name'])}")
            if f.get("md5") and hashlib.md5(data).hexdigest() != f["md5"]: continue
            open(os.path.join(out, local), "wb").write(data)
            lines.append(f"{local}  # archive.org/details/{ident} · {lic} · {meta['metadata']['licenseurl']} · md5 {f.get('md5')} · {g}")
            seen.add(ident); taken += 1
        print(f"{g}: {taken} files", file=sys.stderr)
    with open(manifest, "w") as m:
        m.write("# Energy calibration set (C10), built by tools/analysis-ref/build_calibration_set.py. CC0, CC BY or public domain only.\n")
        m.write("\n".join(lines) + "\n")
    print(f"{len(lines)} files", file=sys.stderr)

if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
