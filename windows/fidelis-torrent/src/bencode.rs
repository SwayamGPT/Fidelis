//! A bounded bencode parser: Fidelis' own check of torrent metadata **before** librqbit parses it.
//! Every limit is enforced while parsing, before large collections are allocated.

use std::time::{Duration, Instant};

#[derive(Debug, Clone, Copy)]
pub struct Budget {
    pub total_bytes: usize,
    pub info_bytes: usize,
    pub piece_layers_bytes: usize,
    pub piece_layers_entries: usize,
    pub max_files: usize,
    pub max_components: usize,
    pub max_component_bytes: usize,
    pub max_path_bytes: usize,
    pub max_total_size: u64,
    pub max_pieces: u64,
    pub min_piece_len: u64,
    pub max_piece_len: u64,
    pub max_depth: usize,
    pub max_elements: usize,
    pub deadline: Duration,
}

impl Default for Budget {
    fn default() -> Self {
        Budget {
            total_bytes: 16 << 20,
            info_bytes: 8 << 20,
            piece_layers_bytes: 4 << 20,
            piece_layers_entries: 10_000,
            max_files: 10_000,
            max_components: 32,
            max_component_bytes: 255,
            max_path_bytes: 1024,
            max_total_size: 2 * (1u64 << 40),
            max_pieces: 1_000_000,
            min_piece_len: 16 << 10,
            max_piece_len: 64 << 20,
            max_depth: 32,
            max_elements: 500_000,
            deadline: Duration::from_secs(2),
        }
    }
}

#[derive(Debug)]
pub enum Value<'a> {
    Int(i64),
    Bytes(&'a [u8]),
    List(Vec<Value<'a>>),
    /// Keys in file order, with each value's raw byte span (for the info dictionary).
    Dict(Vec<(&'a [u8], Value<'a>, std::ops::Range<usize>)>),
}

impl<'a> Value<'a> {
    pub fn get(&self, key: &[u8]) -> Option<&Value<'a>> {
        match self { Value::Dict(d) => d.iter().find(|(k, _, _)| *k == key).map(|(_, v, _)| v), _ => None }
    }
    fn span(&self, key: &[u8]) -> Option<std::ops::Range<usize>> {
        match self { Value::Dict(d) => d.iter().find(|(k, _, _)| *k == key).map(|(_, _, s)| s.clone()), _ => None }
    }
    pub fn bytes(&self) -> Option<&'a [u8]> { if let Value::Bytes(b) = self { Some(b) } else { None } }
    pub fn int(&self) -> Option<i64> { if let Value::Int(i) = self { Some(*i) } else { None } }
    pub fn list(&self) -> Option<&Vec<Value<'a>>> { if let Value::List(l) = self { Some(l) } else { None } }
}

#[derive(Debug)]
pub struct BudgetError(pub String);
impl std::fmt::Display for BudgetError { fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result { f.write_str(&self.0) } }
impl std::error::Error for BudgetError {}
fn err<T>(m: impl Into<String>) -> Result<T, BudgetError> { Err(BudgetError(m.into())) }

struct Parser<'a> { b: &'a [u8], p: usize, elements: usize, budget: Budget, start: Instant }

impl<'a> Parser<'a> {
    fn value(&mut self, depth: usize) -> Result<Value<'a>, BudgetError> {
        if depth > self.budget.max_depth { return err(format!("nesting deeper than {}", self.budget.max_depth)); }
        self.elements += 1;
        if self.elements > self.budget.max_elements { return err(format!("more than {} elements", self.budget.max_elements)); }
        if self.elements % 4096 == 0 && self.start.elapsed() > self.budget.deadline { return err("metadata took too long to parse"); }
        match self.b.get(self.p).copied() {
            Some(b'i') => {
                self.p += 1;
                let end = self.b[self.p..].iter().position(|&c| c == b'e').ok_or(BudgetError("unterminated integer".into()))? + self.p;
                let s = std::str::from_utf8(&self.b[self.p..end]).map_err(|_| BudgetError("bad integer".into()))?;
                if s.is_empty() || s.len() > 20 || (s.starts_with('0') && s.len() > 1) || s.starts_with("-0") { return err("non-canonical integer"); }
                let v: i64 = s.parse().map_err(|_| BudgetError("bad integer".into()))?;
                self.p = end + 1;
                Ok(Value::Int(v))
            }
            Some(b'l') => {
                self.p += 1;
                let mut v = Vec::new();
                while self.b.get(self.p) != Some(&b'e') {
                    if self.p >= self.b.len() { return err("unterminated list"); }
                    v.push(self.value(depth + 1)?);
                }
                self.p += 1;
                Ok(Value::List(v))
            }
            Some(b'd') => {
                self.p += 1;
                let mut v: Vec<(&'a [u8], Value<'a>, std::ops::Range<usize>)> = Vec::new();
                while self.b.get(self.p) != Some(&b'e') {
                    if self.p >= self.b.len() { return err("unterminated dictionary"); }
                    let k = match self.value(depth + 1)? { Value::Bytes(k) => k, _ => return err("dictionary key is not a string") };
                    let s = self.p;
                    let val = self.value(depth + 1)?;
                    v.push((k, val, s..self.p));
                }
                self.p += 1;
                Ok(Value::Dict(v))
            }
            Some(c) if c.is_ascii_digit() => {
                let colon = self.b[self.p..].iter().take(12).position(|&c| c == b':').ok_or(BudgetError("bad string length".into()))? + self.p;
                let n: usize = std::str::from_utf8(&self.b[self.p..colon]).ok().and_then(|s| s.parse().ok()).ok_or(BudgetError("bad string length".into()))?;
                let start = colon + 1;
                let end = start.checked_add(n).filter(|&e| e <= self.b.len()).ok_or(BudgetError("string runs past the end".into()))?;
                self.p = end;
                Ok(Value::Bytes(&self.b[start..end]))
            }
            _ => err("malformed bencode"),
        }
    }
}

pub fn parse<'a>(b: &'a [u8], budget: Budget) -> Result<Value<'a>, BudgetError> {
    let mut p = Parser { b, p: 0, elements: 0, budget, start: Instant::now() };
    let v = p.value(0)?;
    if p.p != b.len() { return err("trailing bytes after the metadata"); }
    Ok(v)
}

/// One file as the metadata lists it: raw path components (never lossily decoded).
#[derive(Debug, Clone)]
pub struct RawFile { pub path: Vec<Vec<u8>>, pub path_utf8: Option<Vec<Vec<u8>>>, pub length: u64, pub padding: bool }

#[derive(Debug)]
pub struct Summary { pub files: Vec<RawFile>, pub piece_length: u64, pub pieces: u64, pub total: u64, pub info_span: std::ops::Range<usize> }

/// Checks a whole `.torrent` against the budget and summarises its info dictionary.
pub fn check_torrent(bytes: &[u8], budget: Budget) -> Result<Summary, BudgetError> {
    if bytes.len() > budget.total_bytes { return err(format!("metadata is {} bytes (budget {})", bytes.len(), budget.total_bytes)); }
    let root = parse(bytes, budget)?;
    let span = root.span(b"info").ok_or(BudgetError("no info dictionary".into()))?;
    if let Some(layers) = root.get(b"piece layers") {
        let Value::Dict(d) = layers else { return err("piece layers is not a dictionary") };
        if d.len() > budget.piece_layers_entries { return err("too many piece layers"); }
        let total: usize = d.iter().map(|(_, v, _)| v.bytes().map(|b| b.len()).unwrap_or(0)).sum();
        if total > budget.piece_layers_bytes { return err(format!("piece layers are {} bytes (budget {})", total, budget.piece_layers_bytes)); }
    }
    let mut s = summarise(root.get(b"info").unwrap(), budget, span.len())?;
    s.info_span = span;
    Ok(s)
}

/// Checks a raw info dictionary (from a magnet's peers) against the budget.
pub fn check_info(bytes: &[u8], budget: Budget) -> Result<Summary, BudgetError> {
    if bytes.len() > budget.info_bytes { return err(format!("info dictionary is {} bytes (budget {})", bytes.len(), budget.info_bytes)); }
    let v = parse(bytes, budget)?;
    let mut s = summarise(&v, budget, bytes.len())?;
    s.info_span = 0..bytes.len();
    Ok(s)
}

fn components(l: &Value) -> Result<Vec<Vec<u8>>, BudgetError> {
    l.list().ok_or(BudgetError("path is not a list".into()))?.iter()
        .map(|c| c.bytes().map(|b| b.to_vec()).ok_or(BudgetError("path component is not a string".into()))).collect()
}

fn summarise(info: &Value, budget: Budget, info_len: usize) -> Result<Summary, BudgetError> {
    if info_len > budget.info_bytes { return err(format!("info dictionary is {} bytes (budget {})", info_len, budget.info_bytes)); }
    let piece_length = info.get(b"piece length").and_then(|v| v.int()).ok_or(BudgetError("no piece length".into()))?;
    let pl = u64::try_from(piece_length).map_err(|_| BudgetError("negative piece length".into()))?;
    if !pl.is_power_of_two() || pl < budget.min_piece_len || pl > budget.max_piece_len { return err(format!("piece length {pl} is outside 16 KiB-64 MiB or not a power of two")); }
    let name = info.get(b"name").and_then(|v| v.bytes()).ok_or(BudgetError("no name".into()))?.to_vec();
    let name_utf8 = info.get(b"name.utf-8").and_then(|v| v.bytes()).map(|b| b.to_vec());
    let mut files = Vec::new();
    if let Some(list) = info.get(b"files") {
        let l = list.list().ok_or(BudgetError("files is not a list".into()))?;
        if l.len() > budget.max_files { return err(format!("{} files (budget {})", l.len(), budget.max_files)); }
        for f in l {
            let length = f.get(b"length").and_then(|v| v.int()).ok_or(BudgetError("file without length".into()))?;
            let length = u64::try_from(length).map_err(|_| BudgetError("negative file length".into()))?;
            let mut path = vec![name.clone()];
            path.extend(components(f.get(b"path").ok_or(BudgetError("file without path".into()))?)?);
            let path_utf8 = match f.get(b"path.utf-8") {
                Some(p) => { let mut v = vec![name_utf8.clone().unwrap_or_else(|| name.clone())]; v.extend(components(p)?); Some(v) }
                None => None,
            };
            let padding = f.get(b"attr").and_then(|a| a.bytes()).map(|a| a.contains(&b'p')).unwrap_or(false);
            files.push(RawFile { path, path_utf8, length, padding });
        }
    } else {
        let length = info.get(b"length").and_then(|v| v.int()).ok_or(BudgetError("no length".into()))?;
        let length = u64::try_from(length).map_err(|_| BudgetError("negative length".into()))?;
        files.push(RawFile { path: vec![name], path_utf8: name_utf8.map(|n| vec![n]), length, padding: false });
    }
    let mut total = 0u64;
    for f in &files {
        total = total.checked_add(f.length).ok_or(BudgetError("total size overflows".into()))?;
        if f.path.len() > budget.max_components { return err(format!("a path has {} components (budget {})", f.path.len(), budget.max_components)); }
        if f.path.iter().any(|c| c.len() > budget.max_component_bytes) { return err("a path component is too long"); }
        if f.path.iter().map(|c| c.len() + 1).sum::<usize>() > budget.max_path_bytes { return err("a path is too long"); }
    }
    if total > budget.max_total_size { return err(format!("declared size {total} exceeds the budget")); }
    let pieces = total.div_ceil(pl);
    if pieces > budget.max_pieces { return err(format!("{pieces} pieces (budget {})", budget.max_pieces)); }
    if let Some(p) = info.get(b"pieces").and_then(|v| v.bytes()) {
        if p.len() as u64 != pieces * 20 { return err("piece hash list does not match the size"); }
    }
    Ok(Summary { files, piece_length: pl, pieces, total, info_span: 0..0 })
}
