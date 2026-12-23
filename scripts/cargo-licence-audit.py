#!/usr/bin/env python3
"""Cargo licence audit (plan step 10).

For every crate that is *shipped* (normal dependencies of the release libraries, on the shipped
targets), the `license` field is parsed as an SPDX expression (AND / OR / WITH, parentheses,
legacy "/"), and must be satisfiable from the allow-list:
  - OR: Fidelis *elects* one allowed branch (preference order below); the election is recorded
  - AND: every term must be allowed
  - WITH: only the listed exceptions
The elections are written to docs/licenses.md between markers; `--check` fails when the committed
table differs (so every change is reviewed). A crate without a `license` field fails unless it is
listed in REVIEWED. Notices: the elected licence's text and the crate's NOTICE file are collected
into THIRD-PARTY-NOTICES (--notices); a missing notice fails. MPL-2.0 crates: their exact sources
are packed for publication (--mpl-sources), as MPL-2.0 section 3.2 requires.
"""
import argparse, json, os, re, subprocess, sys, tarfile

ALLOWED = ["MIT", "Apache-2.0", "BSD-3-Clause", "BSD-2-Clause", "ISC", "Zlib", "Unicode-3.0", "Unicode-DFS-2016", "MPL-2.0", "CDLA-Permissive-2.0"]
PREFERENCE = ["MIT", "Apache-2.0", "BSD-3-Clause", "BSD-2-Clause", "ISC", "Zlib", "Unicode-3.0", "Unicode-DFS-2016", "CDLA-Permissive-2.0", "MPL-2.0"]
EXCEPTIONS = {"LLVM-exception": "Apache-2.0"}
# Crates whose licence was reviewed by hand (no `license` field): name -> elected licence.
REVIEWED = {}
# Elections made by hand, with the reason (the automatic preference would pick a branch whose text the
# crate does not ship): name -> elected licences.
OVERRIDES = {"cesu8": ["Apache-2.0"]}  # "Apache-2.0/MIT"; upstream ships only the Rust project's notice
CRATES = [("windows/fidelis-torrent", ["x86_64-pc-windows-msvc", "aarch64-linux-android"]),
          ("windows/fidelis-audio", ["x86_64-pc-windows-msvc"])]
LICENCE_FILES = {
    "MIT": ["LICENSE-MIT", "LICENSE-MIT.md", "LICENSE.MIT", "LICENSE", "LICENSE.md", "LICENSE.txt", "COPYING"],
    "Apache-2.0": ["LICENSE-APACHE", "LICENSE-APACHE.md", "LICENSE-APACHE2", "LICENSE.APACHE", "LICENSE", "LICENSE.md", "LICENSE.txt"],
}

def tokens(expr):
    return re.findall(r"\(|\)|[A-Za-z0-9.+\-]+", expr.replace("/", " OR "))

def parse(expr):
    """Returns a tree: ('or', [..]) | ('and', [..]) | ('lic', id, exception)."""
    t = tokens(expr); i = 0
    def primary():
        nonlocal i
        if t[i] == "(":
            i += 1; e = disj()
            if t[i] != ")": raise ValueError("unbalanced")
            i += 1; return e
        lic = t[i]; i += 1
        exc = None
        if i < len(t) and t[i] == "WITH": exc = t[i + 1]; i += 2
        return ("lic", lic.rstrip("+"), exc)
    def conj():
        nonlocal i
        parts = [primary()]
        while i < len(t) and t[i] == "AND": i += 1; parts.append(primary())
        return parts[0] if len(parts) == 1 else ("and", parts)
    def disj():
        nonlocal i
        parts = [conj()]
        while i < len(t) and t[i] == "OR": i += 1; parts.append(conj())
        return parts[0] if len(parts) == 1 else ("or", parts)
    e = disj()
    if i != len(t): raise ValueError("trailing tokens in " + expr)
    return e

def elect(node):
    """The elected set of licences (all of them apply), or None if not satisfiable."""
    k = node[0]
    if k == "lic":
        lic, exc = node[1], node[2]
        if lic not in ALLOWED: return None
        if exc and EXCEPTIONS.get(exc) != lic: return None
        return [lic + (f" WITH {exc}" if exc else "")]
    if k == "and":
        out = []
        for p in node[1]:
            e = elect(p)
            if e is None: return None
            out += e
        return out
    options = [e for e in (elect(p) for p in node[1]) if e is not None]
    if not options: return None
    rank = lambda e: max(PREFERENCE.index(x.split(" WITH ")[0]) for x in e)
    return sorted(options, key=rank)[0]

def shipped(crate_dir, targets):
    pkgs = {}
    for target in targets:
        m = json.loads(subprocess.check_output(["cargo", "metadata", "--format-version", "1", "--filter-platform", target, "--locked"], cwd=crate_dir))
        byid = {p["id"]: p for p in m["packages"]}
        nodes = {n["id"]: n for n in m["resolve"]["nodes"]}
        root = m["resolve"]["root"]
        seen, stack = set(), [root]
        while stack:
            pid = stack.pop()
            if pid in seen: continue
            seen.add(pid)
            for d in nodes[pid]["deps"]:
                if any(k["kind"] is None for k in d["dep_kinds"]): stack.append(d["pkg"])
        for pid in seen:
            if pid == root: continue
            p = byid[pid]
            pkgs[(p["name"], p["version"])] = p
    return pkgs

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--check", action="store_true", help="fail if docs/licenses.md is out of date")
    ap.add_argument("--write", action="store_true", help="rewrite the elections table in docs/licenses.md")
    ap.add_argument("--notices", help="write THIRD-PARTY-NOTICES for the Rust crates here")
    ap.add_argument("--mpl-sources", help="write a tar.gz with the sources of every MPL-2.0 crate here")
    a = ap.parse_args()
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    pkgs = {}
    for d, targets in CRATES:
        pkgs.update(shipped(os.path.join(root, d), targets))
    fail = False
    rows = []
    elected_of = {}
    for (name, ver), p in sorted(pkgs.items()):
        expr = p.get("license")
        if not expr:
            if name in REVIEWED: el = [REVIEWED[name]]; expr = "(reviewed: licence file only)"
            else: print(f"::error::{name} {ver} has no licence expression (needs manual review)"); fail = True; continue
        else:
            try: el = elect(parse(expr))
            except ValueError as e: print(f"::error::{name} {ver}: cannot parse licence '{expr}': {e}"); fail = True; continue
            if el is None: print(f"::error::{name} {ver}: licence '{expr}' is not satisfiable from the allow-list"); fail = True; continue
            if name in OVERRIDES:
                ov = OVERRIDES[name]
                if not all(o in ALLOWED and o in expr for o in ov): print(f"::error::{name}: override {ov} is not a branch of '{expr}'"); fail = True; continue
                el = ov
        elected_of[(name, ver)] = el
        rows.append(f"| {name} | {ver} | {expr} | {' AND '.join(el)} |")
    table = "<!-- cargo-elections:start -->\n| Crate | Version | Licence expression | Elected |\n|---|---|---|---|\n" + "\n".join(rows) + "\n<!-- cargo-elections:end -->"
    doc_path = os.path.join(root, "docs/licenses.md")
    doc = open(doc_path).read()
    m = re.search(r"<!-- cargo-elections:start -->.*?<!-- cargo-elections:end -->", doc, re.S)
    current = m.group(0) if m else None
    if a.write:
        doc = doc.replace(current, table) if current else doc.rstrip() + "\n\n## Rust crates (shipped), licence elections\n\nGenerated by `scripts/cargo-licence-audit.py --write`; CI fails when it is out of date.\n\n" + table + "\n"
        open(doc_path, "w").write(doc)
    elif a.check and current != table:
        print("::error::docs/licenses.md: the Rust crate elections are out of date; run scripts/cargo-licence-audit.py --write and review the diff"); fail = True
    if a.notices:
        out = ["THIRD-PARTY NOTICES (Rust crates shipped in fidelis_torrent and fidelis_audio)\n",
               "Sources of MPL-2.0 crates: see third-party-sources-<version>.tar.gz attached to each GitHub release.\n"]
        for (name, ver), el in sorted(elected_of.items()):
            d = os.path.dirname(pkgs[(name, ver)]["manifest_path"])
            files = os.listdir(d)
            if not any(f.upper().startswith(("LICEN", "COPYING")) for f in files):
                # Published without its licence file: the reviewed upstream text (third_party/licences).
                fb = os.path.join(root, "third_party/licences", name)
                if os.path.isdir(fb): d = fb; files = os.listdir(d)
            out.append("\n" + "=" * 78 + f"\n{name} {ver} — {' AND '.join(el)}\n" + "=" * 78 + "\n")
            found = False
            for lic in el:
                base = lic.split(" WITH ")[0]
                cands = LICENCE_FILES.get(base, []) + ["LICENSE", "LICENSE.md", "LICENSE.txt", "COPYING", f"LICENSE-{base}", f"LICENSE-{base.split('-')[0].upper()}"]
                hit = next((f for f in cands if f in files), None) or next((f for f in files if f.upper().startswith("LICEN") or f.upper().startswith("COPYING")), None)
                if hit: out.append(open(os.path.join(d, hit), errors="replace").read()); found = True
            for f in files:
                if f.upper().startswith("NOTICE"): out.append("\n--- NOTICE ---\n" + open(os.path.join(d, f), errors="replace").read())
            if not found:
                print(f"::error::{name} {ver}: no licence/notice file found for {el}"); fail = True
        open(a.notices, "w").write("".join(out))
    if a.mpl_sources:
        mpl = [(k, pkgs[k]) for k, el in elected_of.items() if any(x.startswith("MPL-2.0") for x in el)]
        with tarfile.open(a.mpl_sources, "w:gz") as t:
            for (name, ver), p in mpl:
                t.add(os.path.dirname(p["manifest_path"]), arcname=f"{name}-{ver}")
            if not mpl:
                info = tarfile.TarInfo("README.txt"); data = b"No MPL-2.0 crate is shipped in this release.\n"; info.size = len(data)
                import io; t.addfile(info, io.BytesIO(data))
        print(f"MPL-2.0 sources: {len(mpl)} crate(s) -> {a.mpl_sources}")
    print(f"Cargo licence audit: {len(elected_of)} shipped crates; " + ("FAILED" if fail else "every licence elected from the allow-list"))
    sys.exit(1 if fail else 0)

if __name__ == "__main__":
    main()
