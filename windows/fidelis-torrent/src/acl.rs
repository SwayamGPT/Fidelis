//! Windows: a protected DACL on the payload root and every group directory (plan step 9): Full
//! Control for the current user, SYSTEM and Administrators only, inherited by files and
//! subdirectories, nothing inherited from the parent. Verified after it is set; a mismatch fails.
//! Elsewhere the directories are created with mode 0700.

#[cfg(windows)]
pub fn protect_dir(path: &std::path::Path) -> anyhow::Result<()> {
    use std::os::windows::ffi::OsStrExt;
    use windows_sys::Win32::Foundation::{CloseHandle, LocalFree, HANDLE};
    use windows_sys::Win32::Security::Authorization::*;
    use windows_sys::Win32::Security::*;
    use windows_sys::Win32::System::Threading::{GetCurrentProcess, OpenProcessToken};

    fn wide(s: &std::ffi::OsStr) -> Vec<u16> { s.encode_wide().chain(Some(0)).collect() }

    unsafe {
        // The current user's SID, as a string.
        let mut tok: HANDLE = std::ptr::null_mut();
        if OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &mut tok) == 0 { anyhow::bail!("OpenProcessToken failed"); }
        let mut buf = vec![0u8; 256];
        let mut len = 0u32;
        let ok = GetTokenInformation(tok, TokenUser, buf.as_mut_ptr().cast(), buf.len() as u32, &mut len);
        CloseHandle(tok);
        if ok == 0 { anyhow::bail!("GetTokenInformation failed"); }
        let user = &*(buf.as_ptr() as *const TOKEN_USER);
        let mut sid_str: windows_sys::core::PWSTR = std::ptr::null_mut();
        if ConvertSidToStringSidW(user.User.Sid, &mut sid_str) == 0 { anyhow::bail!("ConvertSidToStringSidW failed"); }
        let mut n = 0; while *sid_str.add(n) != 0 { n += 1; }
        let sid = String::from_utf16_lossy(std::slice::from_raw_parts(sid_str, n));
        LocalFree(sid_str.cast());

        // D:P = protected (no inheritance from the parent); OICI = inherited by files and directories.
        let sddl = format!("D:P(A;OICI;FA;;;{sid})(A;OICI;FA;;;SY)(A;OICI;FA;;;BA)");
        let sddl_w = wide(std::ffi::OsStr::new(&sddl));
        let mut sd: PSECURITY_DESCRIPTOR = std::ptr::null_mut();
        if ConvertStringSecurityDescriptorToSecurityDescriptorW(sddl_w.as_ptr(), SDDL_REVISION_1, &mut sd, std::ptr::null_mut()) == 0 {
            anyhow::bail!("ConvertStringSecurityDescriptorToSecurityDescriptorW failed");
        }
        let (mut present, mut defaulted) = (0, 0);
        let mut dacl: *mut ACL = std::ptr::null_mut();
        GetSecurityDescriptorDacl(sd, &mut present, &mut dacl, &mut defaulted);
        let p = wide(path.as_os_str());
        let rc = SetNamedSecurityInfoW(p.as_ptr(), SE_FILE_OBJECT, DACL_SECURITY_INFORMATION | PROTECTED_DACL_SECURITY_INFORMATION,
            std::ptr::null_mut(), std::ptr::null_mut(), dacl, std::ptr::null());
        LocalFree(sd);
        if rc != 0 { anyhow::bail!("SetNamedSecurityInfoW failed ({rc})"); }

        // Verify: protected, exactly three entries.
        let mut got_dacl: *mut ACL = std::ptr::null_mut();
        let mut got_sd: PSECURITY_DESCRIPTOR = std::ptr::null_mut();
        let rc = GetNamedSecurityInfoW(p.as_ptr(), SE_FILE_OBJECT, DACL_SECURITY_INFORMATION, std::ptr::null_mut(), std::ptr::null_mut(), &mut got_dacl, std::ptr::null_mut(), &mut got_sd);
        if rc != 0 { anyhow::bail!("GetNamedSecurityInfoW failed ({rc})"); }
        let mut control = 0u16; let mut rev = 0u32;
        GetSecurityDescriptorControl(got_sd, &mut control, &mut rev);
        let mut info: ACL_SIZE_INFORMATION = std::mem::zeroed();
        GetAclInformation(got_dacl, (&mut info as *mut ACL_SIZE_INFORMATION).cast(), std::mem::size_of::<ACL_SIZE_INFORMATION>() as u32, AclSizeInformation);
        LocalFree(got_sd);
        if control & SE_DACL_PROTECTED == 0 || info.AceCount != 3 {
            anyhow::bail!("the payload directory's access list is not what Fidelis set (protected: {}, entries: {})", control & SE_DACL_PROTECTED != 0, info.AceCount);
        }
    }
    Ok(())
}

#[cfg(unix)]
pub fn protect_dir(path: &std::path::Path) -> anyhow::Result<()> {
    use std::os::unix::fs::PermissionsExt;
    std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o700))?;
    Ok(())
}

#[cfg(not(any(unix, windows)))]
pub fn protect_dir(_path: &std::path::Path) -> anyhow::Result<()> { Ok(()) }
