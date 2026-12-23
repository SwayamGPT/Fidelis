//! Fidelis-owned torrent storage. librqbit reads and writes only through this: every directory
//! and file is created relative to an already-opened directory handle (cap-std), never by
//! resolving a path string and reopening it, and symlinks are never followed.
//!
//! - Each torrent gets its own fresh directory under the payload root (named from its group id).
//! - New files are created exclusively; on resume an existing file is opened without following
//!   links and checked on the opened handle (regular file, one link) before anything is written.
//! - Bytes of unselected files (pieces that span selection boundaries) go to `parts/<index>`.
//! - Paths are validated from the raw info bytes in `create`, before anything is written.

use crate::bencode::{check_info, Budget};
use crate::paths;
use anyhow::{bail, Context};
use cap_fs_ext::{DirExt, FollowSymlinks, OpenOptionsFollowExt};
use cap_std::fs::{Dir, OpenOptions};
use librqbit::storage::{BoxStorageFactory, StorageFactory, TorrentStorage};
use parking_lot::RwLock;
use std::fs::File;
use std::io::ErrorKind;
use std::path::Path;
use std::sync::Arc;

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Mode {
    /// A new group: its directory must not exist yet.
    New,
    /// Re-adding a journalled group: its directory and files may exist and are validated.
    Resume,
}

#[derive(Clone)]
pub struct FidelisStorageFactory {
    root: Arc<Dir>,
    /// The payload root's path, used only to apply the group directory's access list (Windows).
    root_path: Option<std::path::PathBuf>,
    group_dir: String,
    selected: Option<Vec<usize>>,
    mode: Mode,
    budget: Budget,
}

impl FidelisStorageFactory {
    pub fn new(root: Arc<Dir>, group_dir: String, selected: Option<Vec<usize>>, mode: Mode) -> Self {
        Self { root, root_path: None, group_dir, selected, mode, budget: Budget::default() }
    }

    pub fn with_root_path(mut self, p: std::path::PathBuf) -> Self { self.root_path = Some(p); self
    }
    pub fn boxed(self) -> BoxStorageFactory { librqbit::storage::StorageFactoryExt::boxed(self) }
}

fn open_dir_nofollow(d: &Dir, name: &str) -> std::io::Result<Dir> { d.open_dir_nofollow(name) }

/// Opens or creates one directory component under [parent], never following a link.
fn child_dir(parent: &Dir, name: &str) -> anyhow::Result<Dir> {
    match open_dir_nofollow(parent, name) {
        Ok(d) => Ok(d),
        Err(e) if e.kind() == ErrorKind::NotFound => {
            parent.create_dir(name).with_context(|| format!("creating directory {name:?}"))?;
            Ok(open_dir_nofollow(parent, name).with_context(|| format!("opening directory {name:?}"))?)
        }
        Err(e) => Err(e).with_context(|| format!("{name:?} is not a plain directory")),
    }
}

/// Link count and type, read from the opened handle (never a path).
pub fn check_opened(f: &File) -> anyhow::Result<()> {
    let m = f.metadata()?;
    if !m.is_file() { bail!("not a regular file"); }
    let links = link_count(f)?;
    if links != 1 { bail!("the file has {links} links; refusing to write through it"); }
    Ok(())
}

#[cfg(unix)]
fn link_count(f: &File) -> anyhow::Result<u64> { use std::os::unix::fs::MetadataExt; Ok(f.metadata()?.nlink()) }

#[cfg(windows)]
fn link_count(f: &File) -> anyhow::Result<u64> {
    use std::os::windows::io::AsRawHandle;
    use windows_sys::Win32::Storage::FileSystem::{GetFileInformationByHandle, BY_HANDLE_FILE_INFORMATION};
    let mut info: BY_HANDLE_FILE_INFORMATION = unsafe { std::mem::zeroed() };
    let ok = unsafe { GetFileInformationByHandle(f.as_raw_handle() as _, &mut info) };
    if ok == 0 { bail!("GetFileInformationByHandle failed"); }
    Ok(info.nNumberOfLinks as u64)
}

struct Opened { parent: Arc<Dir>, name: String, file: File }

pub struct FidelisStorage {
    dir: Arc<Dir>,
    targets: Vec<Option<Vec<String>>>,
    mode: Mode,
    files: RwLock<Vec<Option<Opened>>>,
    root: Arc<Dir>,
    group_dir: String,
}

impl StorageFactory for FidelisStorageFactory {
    type Storage = FidelisStorage;

    fn create(&self, _shared: &librqbit::ManagedTorrentShared, metadata: &librqbit::TorrentMetadata) -> anyhow::Result<FidelisStorage> {
        // Validation happens here, from the raw info bytes, before anything is written.
        let summary = check_info(&metadata.info_bytes, self.budget).map_err(|e| anyhow::anyhow!("FT_E_BAD_TORRENT: {e}"))?;
        let validated = paths::validate(&summary.files).map_err(|e| anyhow::anyhow!("FT_E_UNSAFE_PATH: {e}"))?;
        if validated.len() != metadata.file_infos.len() { bail!("file list mismatch between Fidelis and librqbit"); }
        let dir = match self.mode {
            Mode::New => {
                self.root.create_dir(&self.group_dir).with_context(|| "the group directory already exists (unexpected existing entry)")?;
                #[cfg(unix)] {
                    use cap_std::fs::PermissionsExt;
                    self.root.set_permissions(&self.group_dir, cap_std::fs::Permissions::from_mode(0o700))?;
                }
                #[cfg(windows)]
                if let Some(rp) = &self.root_path { crate::acl::protect_dir(&rp.join(&self.group_dir))?; }
                open_dir_nofollow(&self.root, &self.group_dir)?
            }
            Mode::Resume => open_dir_nofollow(&self.root, &self.group_dir).context("the group directory is missing or not a plain directory")?,
        };
        let targets = validated.into_iter().enumerate().map(|(i, comps)| {
            if summary.files[i].padding { return None; }
            let selected = self.selected.as_ref().map(|s| s.contains(&i)).unwrap_or(true);
            Some(if selected { comps } else { vec!["parts".into(), i.to_string()] })
        }).collect();
        Ok(FidelisStorage { dir: Arc::new(dir), targets, mode: self.mode, files: RwLock::new(Vec::new()), root: self.root.clone(), group_dir: self.group_dir.clone() })
    }

    fn clone_box(&self) -> BoxStorageFactory { self.clone().boxed() }
}

/**
 * Opens (or, in [Mode::New], creates exclusively) the file at [comps] under [dir], one component at a
 * time through directory handles, never following a link. An existing file is accepted only in
 * [Mode::Resume] and only after its opened handle passes [check_opened].
 */
pub fn open_under(dir: &Dir, comps: &[String], mode: Mode) -> anyhow::Result<(Arc<Dir>, String, File)> {
    let mut parent = Arc::new(dir.try_clone()?);
    for c in &comps[..comps.len() - 1] { parent = Arc::new(child_dir(&parent, c)?); }
    let name = comps.last().context("empty path")?.clone();
    let mut create = OpenOptions::new();
    create.read(true).write(true).create_new(true);
    create.follow(FollowSymlinks::No);
    let file = match parent.open_with(&name, &create) {
        Ok(f) => f.into_std(),
        Err(e) if e.kind() == ErrorKind::AlreadyExists => {
            if mode == Mode::New { bail!("unexpected existing entry {name:?}"); }
            let mut open = OpenOptions::new();
            open.read(true).write(true);
            open.follow(FollowSymlinks::No);
            let f = parent.open_with(&name, &open).with_context(|| format!("{name:?} is not a plain file"))?.into_std();
            check_opened(&f)?;
            f
        }
        Err(e) => return Err(e).with_context(|| format!("creating {name:?}")),
    };
    Ok((parent, name, file))
}

/// A read-only, validated handle of an existing payload file (for `ft_open_file`): no-follow, regular, one link.
pub fn open_existing_readonly(root: &Dir, group_dir: &str, comps: &[String]) -> anyhow::Result<File> {
    let mut d = open_dir_nofollow(root, group_dir)?;
    for c in &comps[..comps.len() - 1] { d = open_dir_nofollow(&d, c)?; }
    let mut o = OpenOptions::new();
    o.read(true);
    o.follow(FollowSymlinks::No);
    let f = d.open_with(comps.last().context("empty path")?, &o)?.into_std();
    check_opened(&f)?;
    Ok(f)
}

impl FidelisStorage {
    fn open_one(&self, comps: &[String]) -> anyhow::Result<Opened> {
        let (parent, name, file) = open_under(&self.dir, comps, self.mode)?;
        Ok(Opened { parent, name, file })
    }

    fn with<R>(&self, id: usize, f: impl FnOnce(&File) -> anyhow::Result<R>) -> anyhow::Result<R> {
        let g = self.files.read();
        let o = g.get(id).and_then(|o| o.as_ref()).context("no such file (or a padding file)")?;
        f(&o.file)
    }

    /// A new, independent read handle of a completed file (for `ft_open_file`).
    pub fn duplicate(&self, id: usize) -> anyhow::Result<File> { self.with(id, |f| { check_opened(f)?; Ok(f.try_clone()?) }) }
}

#[cfg(unix)]
fn pread(f: &File, buf: &mut [u8], off: u64) -> std::io::Result<()> { use std::os::unix::fs::FileExt; f.read_exact_at(buf, off) }
#[cfg(unix)]
fn pwrite(f: &File, buf: &[u8], off: u64) -> std::io::Result<()> { use std::os::unix::fs::FileExt; f.write_all_at(buf, off) }
#[cfg(windows)]
fn pread(f: &File, mut buf: &mut [u8], mut off: u64) -> std::io::Result<()> {
    use std::os::windows::fs::FileExt;
    while !buf.is_empty() { let n = f.seek_read(buf, off)?; if n == 0 { return Err(ErrorKind::UnexpectedEof.into()); } buf = &mut buf[n..]; off += n as u64; }
    Ok(())
}
#[cfg(windows)]
fn pwrite(f: &File, mut buf: &[u8], mut off: u64) -> std::io::Result<()> {
    use std::os::windows::fs::FileExt;
    while !buf.is_empty() { let n = f.seek_write(buf, off)?; if n == 0 { return Err(ErrorKind::WriteZero.into()); } buf = &buf[n..]; off += n as u64; }
    Ok(())
}

impl TorrentStorage for FidelisStorage {
    fn init(&mut self, _shared: &librqbit::ManagedTorrentShared, _metadata: &librqbit::TorrentMetadata) -> anyhow::Result<()> {
        let mut out = Vec::with_capacity(self.targets.len());
        for t in &self.targets {
            out.push(match t { None => None, Some(comps) => Some(self.open_one(comps)?) });
        }
        *self.files.write() = out;
        Ok(())
    }

    fn pread_exact(&self, file_id: usize, offset: u64, buf: &mut [u8]) -> anyhow::Result<()> {
        self.with(file_id, |f| Ok(pread(f, buf, offset)?))
    }

    fn pwrite_all(&self, file_id: usize, offset: u64, buf: &[u8]) -> anyhow::Result<()> {
        self.with(file_id, |f| pwrite(f, buf, offset).map_err(|e| if e.raw_os_error() == Some(28) { anyhow::anyhow!("FT_E_NO_SPACE: {e}") } else { e.into() }))
    }

    fn remove_file(&self, file_id: usize, _filename: &Path) -> anyhow::Result<()> {
        let g = self.files.read();
        if let Some(Some(o)) = g.get(file_id) { o.parent.remove_file(&o.name)?; }
        Ok(())
    }

    fn remove_directory_if_empty(&self, path: &Path) -> anyhow::Result<()> {
        // Only the group directory itself is ever removed, and only when empty.
        if path.as_os_str().is_empty() { let _ = self.root.remove_dir(&self.group_dir); }
        Ok(())
    }

    fn ensure_file_length(&self, file_id: usize, length: u64) -> anyhow::Result<()> {
        // A write session starts: the handle is re-checked (a link added since would be refused).
        self.with(file_id, |f| { check_opened(f)?; Ok(f.set_len(length)?) })
    }

    fn take(&self) -> anyhow::Result<Box<dyn TorrentStorage>> {
        let g = self.files.read();
        let files = g.iter().map(|o| o.as_ref().map(|o| Ok::<_, anyhow::Error>(Opened { parent: o.parent.clone(), name: o.name.clone(), file: o.file.try_clone()? })).transpose())
            .collect::<anyhow::Result<Vec<_>>>()?;
        Ok(Box::new(FidelisStorage { dir: self.dir.clone(), targets: self.targets.clone(), mode: Mode::Resume, files: RwLock::new(files), root: self.root.clone(), group_dir: self.group_dir.clone() }))
    }
}
