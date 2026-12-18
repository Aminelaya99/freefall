//! API keys in Windows Credential Manager: one generic credential per key
//! variable, target `Freefall/<VARIABLE>`, kept for this Windows user only
//! (CRED_PERSIST_LOCAL_MACHINE: this PC, not roamed). The value is stored as
//! UTF-8 and read back only to hand it to a run.

use windows::Win32::Security::Credentials::{
    CRED_PERSIST_LOCAL_MACHINE, CRED_TYPE_GENERIC, CREDENTIALW, CredDeleteW, CredFree, CredReadW, CredWriteW,
};
use windows::core::{HSTRING, PWSTR};

fn target(env_name: &str) -> HSTRING {
    HSTRING::from(format!("Freefall/{env_name}"))
}

pub fn save(env_name: &str, key: &str) -> Result<(), String> {
    let key = key.trim();
    if key.is_empty() {
        return delete(env_name);
    }
    let target = target(env_name);
    let mut name: Vec<u16> = target.to_string().encode_utf16().chain([0]).collect();
    let mut user: Vec<u16> = env_name.encode_utf16().chain([0]).collect();
    let mut blob = key.as_bytes().to_vec();
    let cred = CREDENTIALW {
        Type: CRED_TYPE_GENERIC,
        TargetName: PWSTR(name.as_mut_ptr()),
        UserName: PWSTR(user.as_mut_ptr()),
        CredentialBlobSize: blob.len() as u32,
        CredentialBlob: blob.as_mut_ptr(),
        Persist: CRED_PERSIST_LOCAL_MACHINE,
        ..Default::default()
    };
    // SAFETY: every pointer in `cred` points into a live local buffer.
    let r = unsafe { CredWriteW(&cred, 0) };
    blob.fill(0);
    r.map_err(|e| format!("cannot save the key in Credential Manager: {e}"))
}

pub fn load(env_name: &str) -> Option<String> {
    let mut p: *mut CREDENTIALW = std::ptr::null_mut();
    // SAFETY: CredReadW fills `p` on success; it is freed with CredFree.
    unsafe {
        CredReadW(&target(env_name), CRED_TYPE_GENERIC, None, &mut p).ok()?;
        let c = &*p;
        let bytes = std::slice::from_raw_parts(c.CredentialBlob, c.CredentialBlobSize as usize);
        let key = String::from_utf8(bytes.to_vec()).ok();
        CredFree(p as *const _);
        key.filter(|k| !k.is_empty())
    }
}

pub fn delete(env_name: &str) -> Result<(), String> {
    // SAFETY: plain call with a valid string.
    match unsafe { CredDeleteW(&target(env_name), CRED_TYPE_GENERIC, None) } {
        Ok(()) => Ok(()),
        Err(_) if load(env_name).is_none() => Ok(()),
        Err(e) => Err(format!("cannot remove the key: {e}")),
    }
}
