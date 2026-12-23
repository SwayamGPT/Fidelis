//! Torrent paths are untrusted. The same rules apply on every OS, before anything is written.
//! Representation: `path.utf-8` when present; otherwise `path`, which must be UTF-8; when both are
//! present they must agree after NFC. On-disk names are the NFC form. Collisions fail closed.

use crate::bencode::RawFile;
use std::collections::HashMap;
use unicode_normalization::UnicodeNormalization;

#[derive(Debug, PartialEq)]
pub enum PathError {
    Unsafe { file: usize, reason: String },
    Collision(Vec<String>),
}

impl std::fmt::Display for PathError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            PathError::Unsafe { file, reason } => write!(f, "file {file}: {reason}"),
            PathError::Collision(p) => write!(f, "these paths collide on some file systems: {}", p.join(", ")),
        }
    }
}
impl std::error::Error for PathError {}

const RESERVED: [&str; 4] = ["CON", "PRN", "AUX", "NUL"];

fn reserved(c: &str) -> bool {
    let stem = c.split('.').next().unwrap_or("").trim_end().to_uppercase();
    if RESERVED.contains(&stem.as_str()) { return true; }
    for p in ["COM", "LPT"] {
        if let Some(rest) = stem.strip_prefix(p) {
            // COM0-9, LPT0-9 and the superscript variants Windows also reserves.
            if rest.chars().count() == 1 && rest.chars().all(|d| d.is_ascii_digit() || matches!(d, '¹' | '²' | '³')) { return true; }
        }
    }
    false
}

/// Checks one already-decoded, NFC component; returns why it is unsafe.
pub fn check_component(c: &str) -> Option<String> {
    if c.is_empty() { return Some("empty path component".into()); }
    if c == "." || c == ".." { return Some(format!("'{c}' is not allowed")); }
    if c.contains('/') || c.contains('\\') { return Some("a separator inside a path component".into()); }
    if c.chars().any(|ch| ch.is_control()) { return Some("a control character in a name".into()); }
    if let Some(ch) = c.chars().find(|ch| matches!(ch, ':' | '*' | '?' | '"' | '<' | '>' | '|')) { return Some(format!("'{ch}' is not allowed in a name")); }
    if c.ends_with('.') || c.ends_with(' ') { return Some("a name may not end with a dot or a space".into()); }
    if reserved(c) { return Some(format!("'{c}' is a reserved device name")); }
    None
}

fn decode(raw: &[Vec<u8>], file: usize) -> Result<Vec<String>, PathError> {
    raw.iter().map(|c| String::from_utf8(c.clone()).map(|s| s.nfc().collect::<String>())
        .map_err(|_| PathError::Unsafe { file, reason: "a path component is not valid UTF-8".into() })).collect()
}

/// The validated on-disk components of every file, in order.
pub fn validate(files: &[RawFile]) -> Result<Vec<Vec<String>>, PathError> {
    let mut out = Vec::with_capacity(files.len());
    for (i, f) in files.iter().enumerate() {
        let comps = match &f.path_utf8 {
            Some(u) => {
                let a = decode(u, i)?;
                // When both are present, the raw path must also be UTF-8 and agree after NFC.
                let b = decode(&f.path, i).map_err(|_| PathError::Unsafe { file: i, reason: "inconsistent file names (path is not UTF-8)".into() })?;
                if a != b { return Err(PathError::Unsafe { file: i, reason: "inconsistent file names (path and path.utf-8 differ)".into() }); }
                a
            }
            None => decode(&f.path, i)?,
        };
        if comps.is_empty() { return Err(PathError::Unsafe { file: i, reason: "empty path".into() }); }
        if let Some(first) = comps.first() {
            if first.len() >= 2 && first.as_bytes()[1] == b':' { return Err(PathError::Unsafe { file: i, reason: "a drive prefix is not allowed".into() }); }
        }
        for c in &comps { if let Some(r) = check_component(c) { return Err(PathError::Unsafe { file: i, reason: r }); } }
        out.push(comps);
    }
    collisions(&out)?;
    Ok(out)
}

/// Strict comparison keys: Unicode full case folding, and per-character simple uppercase (as NTFS compares).
fn keys(c: &str) -> [String; 2] {
    let fold = caseless::default_case_fold_str(c).nfc().collect::<String>();
    let upper: String = c.chars().map(|ch| { let mut u = ch.to_uppercase(); match (u.next(), u.next()) { (Some(x), None) => x, _ => ch } }).collect();
    [fold, upper]
}

fn collisions(paths: &[Vec<String>]) -> Result<(), PathError> {
    // Every prefix of every path is an entry (directories included): a file named like a folder collides too.
    let mut seen: [HashMap<String, String>; 2] = [HashMap::new(), HashMap::new()];
    let mut clashes = Vec::new();
    let mut entries: Vec<(String, Vec<String>)> = Vec::new();
    // Two files with the same on-disk (NFC) path are one destination: always a collision.
    let mut files_seen = std::collections::HashSet::new();
    for p in paths {
        let full = p.join("/");
        if !files_seen.insert(full.clone()) { clashes.push(format!("{full} (listed twice)")); }
    }
    for p in paths {
        for n in 1..=p.len() {
            let display = p[..n].join("/");
            if entries.iter().any(|(d, _)| *d == display) { continue; } // the same directory, listed again
            entries.push((display, p[..n].to_vec()));
        }
    }
    for (display, comps) in &entries {
        for k in 0..2 {
            let key = comps.iter().map(|c| keys(c)[k].clone()).collect::<Vec<_>>().join("/");
            if let Some(prev) = seen[k].get(&key) {
                if prev != display { clashes.push(format!("{prev} ⇄ {display}")); }
            } else { seen[k].insert(key, display.clone()); }
        }
    }
    if clashes.is_empty() { Ok(()) } else { clashes.sort(); clashes.dedup(); Err(PathError::Collision(clashes)) }
}
