#!/usr/bin/env python3
"""
Pins the DJ model catalogue (C12): for each entry, the repository's current commit (an immutable revision),
the GGUF file of the wanted quantisation, its size and SHA-256 (computed from the file itself), and for
non-commercial models the SHA-256 of the licence file at that revision so a person can review its exact text.
`licenceChecked` is never set here: that is a human decision.

    python3 tools/model-ref/pin_models.py <models-v1.json> <out.json>
"""
import hashlib, json, sys, urllib.request

UA = {"User-Agent": "Fidelis-pin-script"}

def get_json(url):
    with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=60) as r:
        return json.load(r)

def hash_url(url):
    h, n = hashlib.sha256(), 0
    with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=120) as r:
        while True:
            b = r.read(1 << 20)
            if not b: break
            h.update(b); n += len(b)
    return n, h.hexdigest()

def main(src, out):
    cat = json.load(open(src))
    print("| model | revision | file | size | sha256 |\n|---|---|---|---|---|")
    for m in cat["models"]:
        info = get_json(f"https://huggingface.co/api/models/{m['repo']}")
        rev = info["sha"]
        files = [s["rfilename"] for s in info.get("siblings", [])]
        want = m["quant"].lower()
        gguf = sorted(f for f in files if f.lower().endswith(".gguf") and want in f.lower())
        if not gguf:
            print(f"| {m['id']} | {rev[:10]} | no {m['quant']} file | | |"); continue
        f = gguf[0]
        size, sha = hash_url(f"https://huggingface.co/{m['repo']}/resolve/{rev}/{f}")
        m.update(revision=rev, file=f, size=size, sha256=sha)
        if m.get("nonCommercial"):
            lic = next((x for x in files if x.upper().startswith("LICENSE")), None)
            if lic:
                _, lsha = hash_url(f"https://huggingface.co/{m['repo']}/resolve/{rev}/{lic}")
                m["licenceFile"] = lic; m["licenceSha256"] = lsha
                m["licenceUrl"] = f"https://huggingface.co/{m['repo']}/blob/{rev}/{lic}"
        print(f"| {m['id']} | {rev[:10]} | {f} | {size} | {sha[:16]}… |")
    json.dump(cat, open(out, "w"), indent=2)

if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
