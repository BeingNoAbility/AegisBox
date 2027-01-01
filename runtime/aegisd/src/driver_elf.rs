//! Pure-Rust bounded ELF64 `ET_DYN` ABI classifier for external Linux GPU driver overlays.
//!
//! Strictly separates Linux guest drivers (`glibc` / `musl`) from Android Bionic `.so` libraries
//! (such as AdrenoTools `.adpkg` packages linking `libc.so` / `liblog.so`) and wrong-architecture
//! binaries before `aegisd` ever selects Track 1 Turnip or mounts `/run/aegis/drivers`.

use std::collections::HashSet;
use std::fs;
use std::io::{Cursor, Read, Seek, SeekFrom};
use std::path::Path;

#[allow(dead_code)]
pub const EM_X86_64: u16 = 62;
#[allow(dead_code)]
pub const EM_AARCH64: u16 = 183;

const ELF_MAGIC: [u8; 4] = [0x7f, b'E', b'L', b'F'];
const ELFCLASS64: u8 = 2;
const ELFDATA2LSB: u8 = 1;
const EV_CURRENT: u8 = 1;
const ET_DYN: u16 = 3;

const SHT_STRTAB: u32 = 3;
const SHT_DYNAMIC: u32 = 6;
const PT_LOAD: u32 = 1;
const PT_DYNAMIC: u32 = 2;

const DT_NULL: u64 = 0;
const DT_NEEDED: u64 = 1;
const DT_STRTAB: u64 = 5;
const DT_STRSZ: u64 = 10;

// Bounded I/O caps so a malicious or malformed `.so` cannot OOM or DoS `aegisd`.
const MAX_HEADERS: usize = 256;
const MAX_HEADER_TABLE_BYTES: u64 = 64 * 1024;
const MAX_DYNAMIC_BYTES: u64 = 64 * 1024;
const MAX_STRTAB_BYTES: u64 = 512 * 1024;
const MAX_NEEDED_COUNT: usize = 128;
const MAX_ICD_JSON_BYTES: u64 = 64 * 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum GuestLibc {
    Glibc,
    Musl,
    Unknown,
}

fn path_entry_exists_no_dir(path: &Path) -> bool {
    fs::symlink_metadata(path)
        .map(|m| m.file_type().is_file() || m.file_type().is_symlink())
        .unwrap_or(false)
}

/// Detect the guest rootfs libc ABI in `<0.1ms` using `lstat` (`symlink_metadata`) only.
/// Works identically pre-`pivot_root` on `/mnt/newroot` and post-`pivot_root` on
/// `/proc/{leader_pid}/root`, even across merged-`/usr` symlinks.
/// Checks musl FIRST so Alpine rootfses with `gcompat` still resolve to `GuestLibc::Musl`.
pub fn detect_guest_libc(root: &Path) -> GuestLibc {
    #[cfg(target_arch = "aarch64")]
    const MUSL_CANDIDATES: &[&str] = &[
        "lib/ld-musl-aarch64.so.1",
        "usr/lib/ld-musl-aarch64.so.1",
        "lib/libc.musl-aarch64.so.1",
        "usr/lib/libc.musl-aarch64.so.1",
    ];
    #[cfg(target_arch = "x86_64")]
    const MUSL_CANDIDATES: &[&str] = &[
        "lib/ld-musl-x86_64.so.1",
        "usr/lib/ld-musl-x86_64.so.1",
        "lib/libc.musl-x86_64.so.1",
        "usr/lib/libc.musl-x86_64.so.1",
    ];
    #[cfg(not(any(target_arch = "aarch64", target_arch = "x86_64")))]
    const MUSL_CANDIDATES: &[&str] = &[];

    #[cfg(target_arch = "aarch64")]
    const GLIBC_CANDIDATES: &[&str] = &[
        "usr/lib/aarch64-linux-gnu/libc.so.6",
        "lib/aarch64-linux-gnu/libc.so.6",
        "usr/lib/libc.so.6",
        "usr/lib64/libc.so.6",
        "lib64/libc.so.6",
        "lib/libc.so.6",
    ];
    #[cfg(target_arch = "x86_64")]
    const GLIBC_CANDIDATES: &[&str] = &[
        "usr/lib/x86_64-linux-gnu/libc.so.6",
        "lib/x86_64-linux-gnu/libc.so.6",
        "usr/lib/libc.so.6",
        "usr/lib64/libc.so.6",
        "lib64/libc.so.6",
        "lib/libc.so.6",
    ];
    #[cfg(not(any(target_arch = "aarch64", target_arch = "x86_64")))]
    const GLIBC_CANDIDATES: &[&str] = &[];

    if MUSL_CANDIDATES
        .iter()
        .any(|rel| path_entry_exists_no_dir(&root.join(rel)))
    {
        return GuestLibc::Musl;
    }
    if GLIBC_CANDIDATES
        .iter()
        .any(|rel| path_entry_exists_no_dir(&root.join(rel)))
    {
        return GuestLibc::Glibc;
    }
    GuestLibc::Unknown
}

/// Probe whether the guest rootfs has `libvulkan.so.1` installed in standard multiarch,
/// Alpine, Arch, or Fedora/RHEL library directories (used for non-blocking diagnostics).
pub fn guest_has_vulkan_loader(root: &Path) -> bool {
    const VULKAN_LOADER_CANDIDATES: &[&str] = &[
        "usr/lib/aarch64-linux-gnu/libvulkan.so.1",
        "usr/lib/x86_64-linux-gnu/libvulkan.so.1",
        "usr/lib/libvulkan.so.1",
        "lib/libvulkan.so.1",
        "usr/lib64/libvulkan.so.1",
    ];
    VULKAN_LOADER_CANDIDATES
        .iter()
        .any(|rel| path_entry_exists_no_dir(&root.join(rel)))
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DriverElfClass {
    LinuxGlibc,
    LinuxMusl,
    AndroidBionic,
    WrongArch(u16),
    InvalidElf,
}

pub fn host_expected_elf_machine() -> u16 {
    #[cfg(target_arch = "aarch64")]
    {
        EM_AARCH64
    }
    #[cfg(target_arch = "x86_64")]
    {
        EM_X86_64
    }
    #[cfg(not(any(target_arch = "aarch64", target_arch = "x86_64")))]
    {
        0
    }
}

pub fn classify_driver_so_path(path: &Path, expected_machine: u16) -> DriverElfClass {
    #[cfg(not(unix))]
    if !fs::symlink_metadata(path)
        .map(|m| m.file_type().is_file())
        .unwrap_or(false)
    {
        return DriverElfClass::InvalidElf;
    }
    let mut opts = fs::OpenOptions::new();
    opts.read(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK);
    }
    let Ok(mut file) = opts.open(path) else {
        return DriverElfClass::InvalidElf;
    };
    let Ok(meta) = file.metadata() else {
        return DriverElfClass::InvalidElf;
    };
    if !meta.is_file() {
        return DriverElfClass::InvalidElf;
    }
    classify_driver_so_reader(&mut file, meta.len(), expected_machine)
}

#[allow(dead_code)]
pub fn classify_driver_so_bytes(bytes: &[u8], expected_machine: u16) -> DriverElfClass {
    let mut cursor = Cursor::new(bytes);
    classify_driver_so_reader(&mut cursor, bytes.len() as u64, expected_machine)
}

/// Return true ONLY if `path` is a bounded regular file (never a symlink) containing valid
/// Khronos ICD JSON whose `ICD.library_path` points to `/run/aegis/drivers/<leaf>` or `./<leaf>`
/// where `<leaf>` is one of the validated Linux Vulkan `.so` filenames in `valid_vk_sos`.
pub fn is_valid_vulkan_icd_json_for_sos(path: &Path, valid_vk_sos: &HashSet<String>) -> bool {
    #[cfg(not(unix))]
    if !fs::symlink_metadata(path)
        .map(|m| m.file_type().is_file())
        .unwrap_or(false)
    {
        return false;
    }
    let mut opts = fs::OpenOptions::new();
    opts.read(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK);
    }
    let Ok(file) = opts.open(path) else { return false };
    let Ok(meta) = file.metadata() else { return false };
    if !meta.is_file() || meta.len() > MAX_ICD_JSON_BYTES {
        return false;
    }
    let mut text = String::new();
    if file
        .take(MAX_ICD_JSON_BYTES.saturating_add(1))
        .read_to_string(&mut text)
        .is_err()
        || text.len() as u64 > MAX_ICD_JSON_BYTES
    {
        return false;
    }
    let Ok(val) = serde_json::from_str::<serde_json::Value>(&text) else {
        return false;
    };
    let Some(lib_path) = val
        .get("ICD")
        .and_then(|icd| icd.get("library_path"))
        .and_then(|p| p.as_str())
    else {
        return false;
    };
    let Some(leaf) = lib_path
        .strip_prefix("/run/aegis/drivers/")
        .or_else(|| lib_path.strip_prefix("./"))
    else {
        return false;
    };
    !leaf.is_empty()
        && !leaf.contains('/')
        && !leaf.contains('\\')
        && leaf != "."
        && leaf != ".."
        && valid_vk_sos.contains(leaf)
}

fn read_u16_le(buf: &[u8], off: usize) -> Option<u16> {
    let b: [u8; 2] = buf.get(off..off + 2)?.try_into().ok()?;
    Some(u16::from_le_bytes(b))
}

fn read_u32_le(buf: &[u8], off: usize) -> Option<u32> {
    let b: [u8; 4] = buf.get(off..off + 4)?.try_into().ok()?;
    Some(u32::from_le_bytes(b))
}

fn read_u64_le(buf: &[u8], off: usize) -> Option<u64> {
    let b: [u8; 8] = buf.get(off..off + 8)?.try_into().ok()?;
    Some(u64::from_le_bytes(b))
}

fn read_bounded<R: Read + Seek>(
    reader: &mut R,
    file_len: u64,
    off: u64,
    len: u64,
    cap: u64,
) -> Option<Vec<u8>> {
    if len == 0 || len > cap {
        return None;
    }
    if off.checked_add(len)? > file_len {
        return None;
    }
    let len_usize = usize::try_from(len).ok()?;
    reader.seek(SeekFrom::Start(off)).ok()?;
    let mut buf = vec![0u8; len_usize];
    reader.read_exact(&mut buf).ok()?;
    Some(buf)
}

fn extract_cstr(strtab: &[u8], off: u64) -> Option<String> {
    let start = usize::try_from(off).ok()?;
    let tail = strtab.get(start..)?;
    let nul = tail.iter().position(|&b| b == 0)?;
    let s = std::str::from_utf8(&tail[..nul]).ok()?;
    Some(s.to_string())
}

fn parse_dyn_needed_from_tables(dyn_buf: &[u8], strtab: &[u8]) -> Option<Vec<String>> {
    let (entries, rem) = dyn_buf.as_chunks::<16>();
    if !rem.is_empty() {
        return None;
    }
    let mut needed = Vec::new();
    for ent in entries {
        let d_tag = read_u64_le(ent, 0)?;
        let d_val = read_u64_le(ent, 8)?;
        if d_tag == DT_NULL {
            break;
        }
        if d_tag == DT_NEEDED {
            if needed.len() >= MAX_NEEDED_COUNT {
                return None;
            }
            needed.push(extract_cstr(strtab, d_val)?);
        }
    }
    Some(needed)
}

fn extract_needed_from_sections<R: Read + Seek>(
    reader: &mut R,
    file_len: u64,
    e_shoff: u64,
    e_shentsize: u16,
    e_shnum: u16,
) -> Result<Option<Vec<String>>, ()> {
    if e_shnum == 0 || e_shoff == 0 {
        return Ok(None);
    }
    let shnum = usize::from(e_shnum);
    let shentsize = usize::from(e_shentsize);
    if shnum > MAX_HEADERS || shentsize < 64 {
        return Err(());
    }
    let tbl_bytes = u64::from(e_shnum)
        .checked_mul(u64::from(e_shentsize))
        .ok_or(())?;
    let sh_buf =
        read_bounded(reader, file_len, e_shoff, tbl_bytes, MAX_HEADER_TABLE_BYTES).ok_or(())?;

    let mut dyn_meta: Option<(u64, u64, usize)> = None;
    for i in 0..shnum {
        let base = i.checked_mul(shentsize).ok_or(())?;
        let sh_type = read_u32_le(&sh_buf, base + 4).ok_or(())?;
        if sh_type == SHT_DYNAMIC {
            let sh_offset = read_u64_le(&sh_buf, base + 24).ok_or(())?;
            let sh_size = read_u64_le(&sh_buf, base + 32).ok_or(())?;
            let sh_link = usize::try_from(read_u32_le(&sh_buf, base + 40).ok_or(())?).map_err(|_| ())?;
            dyn_meta = Some((sh_offset, sh_size, sh_link));
            break;
        }
    }
    let Some((dyn_off, dyn_sz, str_idx)) = dyn_meta else {
        return Ok(None);
    };
    if str_idx >= shnum {
        return Err(());
    }
    let str_base = str_idx.checked_mul(shentsize).ok_or(())?;
    let str_type = read_u32_le(&sh_buf, str_base + 4).ok_or(())?;
    if str_type != SHT_STRTAB {
        return Err(());
    }
    let str_off = read_u64_le(&sh_buf, str_base + 24).ok_or(())?;
    let str_sz = read_u64_le(&sh_buf, str_base + 32).ok_or(())?;

    let dyn_buf = read_bounded(reader, file_len, dyn_off, dyn_sz, MAX_DYNAMIC_BYTES).ok_or(())?;
    let strtab = read_bounded(reader, file_len, str_off, str_sz, MAX_STRTAB_BYTES).ok_or(())?;
    let needed = parse_dyn_needed_from_tables(&dyn_buf, &strtab).ok_or(())?;
    Ok(Some(needed))
}

struct PtLoad {
    vaddr: u64,
    offset: u64,
    filesz: u64,
}

fn extract_needed_from_phdrs<R: Read + Seek>(
    reader: &mut R,
    file_len: u64,
    e_phoff: u64,
    e_phentsize: u16,
    e_phnum: u16,
) -> Option<Vec<String>> {
    if e_phnum == 0 || e_phoff == 0 {
        return None;
    }
    let phnum = usize::from(e_phnum);
    let phentsize = usize::from(e_phentsize);
    if phnum > MAX_HEADERS || phentsize < 56 {
        return None;
    }
    let tbl_bytes = u64::from(e_phnum).checked_mul(u64::from(e_phentsize))?;
    let ph_buf = read_bounded(reader, file_len, e_phoff, tbl_bytes, MAX_HEADER_TABLE_BYTES)?;

    let mut loads = Vec::new();
    let mut dyn_seg: Option<(u64, u64)> = None;
    for i in 0..phnum {
        let base = i.checked_mul(phentsize)?;
        let p_type = read_u32_le(&ph_buf, base)?;
        let p_offset = read_u64_le(&ph_buf, base + 8)?;
        let p_vaddr = read_u64_le(&ph_buf, base + 16)?;
        let p_filesz = read_u64_le(&ph_buf, base + 32)?;
        if p_type == PT_LOAD && p_filesz > 0 {
            loads.push(PtLoad {
                vaddr: p_vaddr,
                offset: p_offset,
                filesz: p_filesz,
            });
        } else if p_type == PT_DYNAMIC && dyn_seg.is_none() {
            dyn_seg = Some((p_offset, p_filesz));
        }
    }
    let (dyn_off, dyn_sz) = dyn_seg?;
    let dyn_buf = read_bounded(reader, file_len, dyn_off, dyn_sz, MAX_DYNAMIC_BYTES)?;
    let (entries, rem) = dyn_buf.as_chunks::<16>();
    if !rem.is_empty() {
        return None;
    }

    let mut needed_offs = Vec::new();
    let mut strtab_vaddr: Option<u64> = None;
    let mut strtab_sz: Option<u64> = None;
    for ent in entries {
        let d_tag = read_u64_le(ent, 0)?;
        let d_val = read_u64_le(ent, 8)?;
        match d_tag {
            DT_NULL => break,
            DT_NEEDED => {
                if needed_offs.len() >= MAX_NEEDED_COUNT {
                    return None;
                }
                needed_offs.push(d_val);
            }
            DT_STRTAB => strtab_vaddr = Some(d_val),
            DT_STRSZ => strtab_sz = Some(d_val),
            _ => {}
        }
    }
    let str_vaddr = strtab_vaddr?;
    let str_sz = strtab_sz?;
    let str_file_off = loads.iter().find_map(|seg| {
        let delta = str_vaddr.checked_sub(seg.vaddr)?;
        let rel_end = delta.checked_add(str_sz)?;
        if rel_end <= seg.filesz {
            seg.offset.checked_add(delta)
        } else {
            None
        }
    })?;
    let strtab = read_bounded(reader, file_len, str_file_off, str_sz, MAX_STRTAB_BYTES)?;
    let mut needed = Vec::with_capacity(needed_offs.len());
    for off in needed_offs {
        needed.push(extract_cstr(&strtab, off)?);
    }
    Some(needed)
}

fn classify_needed(needed: &[String]) -> DriverElfClass {
    if needed.iter().any(|n| {
        matches!(
            n.as_str(),
            "libc.so" | "liblog.so" | "libandroid.so" | "libnativewindow.so"
        )
    }) {
        return DriverElfClass::AndroidBionic;
    }
    if needed.iter().any(|n| n == "libc.so.6") {
        return DriverElfClass::LinuxGlibc;
    }
    if needed
        .iter()
        .any(|n| n.starts_with("libc.musl-") || n.starts_with("ld-musl-"))
    {
        return DriverElfClass::LinuxMusl;
    }
    DriverElfClass::InvalidElf
}

fn classify_driver_so_reader<R: Read + Seek>(
    reader: &mut R,
    file_len: u64,
    expected_machine: u16,
) -> DriverElfClass {
    let Some(hdr) = read_bounded(reader, file_len, 0, 64, 64) else {
        return DriverElfClass::InvalidElf;
    };
    if hdr[0..4] != ELF_MAGIC
        || hdr[4] != ELFCLASS64
        || hdr[5] != ELFDATA2LSB
        || hdr[6] != EV_CURRENT
    {
        return DriverElfClass::InvalidElf;
    }
    let (Some(e_type), Some(e_machine)) = (read_u16_le(&hdr, 16), read_u16_le(&hdr, 18)) else {
        return DriverElfClass::InvalidElf;
    };
    if e_type != ET_DYN {
        return DriverElfClass::InvalidElf;
    }
    if e_machine != expected_machine {
        return DriverElfClass::WrongArch(e_machine);
    }
    let (
        Some(e_phoff),
        Some(e_shoff),
        Some(e_phentsize),
        Some(e_phnum),
        Some(e_shentsize),
        Some(e_shnum),
    ) = (
        read_u64_le(&hdr, 32),
        read_u64_le(&hdr, 40),
        read_u16_le(&hdr, 54),
        read_u16_le(&hdr, 56),
        read_u16_le(&hdr, 58),
        read_u16_le(&hdr, 60),
    )
    else {
        return DriverElfClass::InvalidElf;
    };

    let needed = match extract_needed_from_sections(reader, file_len, e_shoff, e_shentsize, e_shnum)
    {
        Ok(Some(v)) => v,
        Ok(None) => match extract_needed_from_phdrs(reader, file_len, e_phoff, e_phentsize, e_phnum)
        {
            Some(v) => v,
            None => return DriverElfClass::InvalidElf,
        },
        Err(()) => return DriverElfClass::InvalidElf,
    };
    classify_needed(&needed)
}

#[cfg(test)]
pub(crate) fn build_minimal_test_elf64_so_opts(
    machine: u16,
    needed: &[&str],
    with_sections: bool,
    load_vaddr_bias: u64,
) -> Vec<u8> {
    let ph_off: u64 = 64;
    let ph_num: u16 = 2;
    let str_off: u64 = ph_off + u64::from(ph_num) * 56; // 176, 8-byte aligned

    let mut strtab: Vec<u8> = vec![0];
    let mut name_offs: Vec<u64> = Vec::with_capacity(needed.len());
    for s in needed {
        name_offs.push(strtab.len() as u64);
        strtab.extend_from_slice(s.as_bytes());
        strtab.push(0);
    }
    let str_sz = strtab.len() as u64;
    let dyn_off = (str_off + str_sz + 7) & !7;

    let mut dyn_sec: Vec<u8> = Vec::new();
    let push_dyn = |buf: &mut Vec<u8>, tag: u64, val: u64| {
        buf.extend_from_slice(&tag.to_le_bytes());
        buf.extend_from_slice(&val.to_le_bytes());
    };
    for &off in &name_offs {
        push_dyn(&mut dyn_sec, DT_NEEDED, off);
    }
    push_dyn(&mut dyn_sec, DT_STRTAB, load_vaddr_bias + str_off);
    push_dyn(&mut dyn_sec, DT_STRSZ, str_sz);
    push_dyn(&mut dyn_sec, DT_NULL, 0);
    let dyn_sz = dyn_sec.len() as u64;

    let load_filesz = dyn_off + dyn_sz;
    let sh_off = if with_sections {
        (load_filesz + 7) & !7
    } else {
        0
    };
    let sh_num: u16 = if with_sections { 3 } else { 0 };

    let mut out = vec![0u8; 64];
    out[0..4].copy_from_slice(&ELF_MAGIC);
    out[4] = ELFCLASS64;
    out[5] = ELFDATA2LSB;
    out[6] = EV_CURRENT;
    out[16..18].copy_from_slice(&ET_DYN.to_le_bytes());
    out[18..20].copy_from_slice(&machine.to_le_bytes());
    out[20..24].copy_from_slice(&1u32.to_le_bytes());
    out[32..40].copy_from_slice(&ph_off.to_le_bytes());
    out[40..48].copy_from_slice(&sh_off.to_le_bytes());
    out[52..54].copy_from_slice(&64u16.to_le_bytes());
    out[54..56].copy_from_slice(&56u16.to_le_bytes());
    out[56..58].copy_from_slice(&ph_num.to_le_bytes());
    out[58..60].copy_from_slice(&64u16.to_le_bytes());
    out[60..62].copy_from_slice(&sh_num.to_le_bytes());

    let push_phdr = |buf: &mut Vec<u8>, p_type: u32, p_flags: u32, off: u64, vaddr: u64, sz: u64| {
        buf.extend_from_slice(&p_type.to_le_bytes());
        buf.extend_from_slice(&p_flags.to_le_bytes());
        buf.extend_from_slice(&off.to_le_bytes());
        buf.extend_from_slice(&vaddr.to_le_bytes());
        buf.extend_from_slice(&vaddr.to_le_bytes());
        buf.extend_from_slice(&sz.to_le_bytes());
        buf.extend_from_slice(&sz.to_le_bytes());
        buf.extend_from_slice(&4096u64.to_le_bytes());
    };
    push_phdr(&mut out, PT_LOAD, 5, 0, load_vaddr_bias, load_filesz);
    push_phdr(
        &mut out,
        PT_DYNAMIC,
        6,
        dyn_off,
        load_vaddr_bias + dyn_off,
        dyn_sz,
    );

    out.extend_from_slice(&strtab);
    out.resize(dyn_off as usize, 0);
    out.extend_from_slice(&dyn_sec);

    if with_sections {
        out.resize(sh_off as usize, 0);
        // SHT_NULL
        out.extend_from_slice(&[0u8; 64]);
        // SHT_STRTAB (index 1)
        let mut sh_str = [0u8; 64];
        sh_str[4..8].copy_from_slice(&SHT_STRTAB.to_le_bytes());
        sh_str[24..32].copy_from_slice(&str_off.to_le_bytes());
        sh_str[32..40].copy_from_slice(&str_sz.to_le_bytes());
        out.extend_from_slice(&sh_str);
        // SHT_DYNAMIC (index 2, sh_link = 1)
        let mut sh_dyn = [0u8; 64];
        sh_dyn[4..8].copy_from_slice(&SHT_DYNAMIC.to_le_bytes());
        sh_dyn[24..32].copy_from_slice(&dyn_off.to_le_bytes());
        sh_dyn[32..40].copy_from_slice(&dyn_sz.to_le_bytes());
        sh_dyn[40..44].copy_from_slice(&1u32.to_le_bytes());
        sh_dyn[56..64].copy_from_slice(&16u64.to_le_bytes());
        out.extend_from_slice(&sh_dyn);
    }
    out
}

#[cfg(test)]
pub(crate) fn build_minimal_test_elf64_so(machine: u16, needed: &[&str]) -> Vec<u8> {
    build_minimal_test_elf64_so_opts(machine, needed, true, 0)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn classifies_glibc_and_musl_linux_drivers() {
        let glibc = build_minimal_test_elf64_so(EM_AARCH64, &["libdrm.so.2", "libc.so.6"]);
        assert_eq!(
            classify_driver_so_bytes(&glibc, EM_AARCH64),
            DriverElfClass::LinuxGlibc
        );
        let musl = build_minimal_test_elf64_so(EM_X86_64, &["libc.musl-x86_64.so.1"]);
        assert_eq!(
            classify_driver_so_bytes(&musl, EM_X86_64),
            DriverElfClass::LinuxMusl
        );
        let ld_musl = build_minimal_test_elf64_so(EM_AARCH64, &["ld-musl-aarch64.so.1"]);
        assert_eq!(
            classify_driver_so_bytes(&ld_musl, EM_AARCH64),
            DriverElfClass::LinuxMusl
        );
    }

    #[test]
    fn hard_rejects_android_bionic_libraries() {
        for bionic_dep in ["libc.so", "liblog.so", "libandroid.so", "libnativewindow.so"] {
            let so = build_minimal_test_elf64_so(EM_AARCH64, &["libm.so", bionic_dep]);
            assert_eq!(
                classify_driver_so_bytes(&so, EM_AARCH64),
                DriverElfClass::AndroidBionic,
                "dependency {bionic_dep} must classify as AndroidBionic"
            );
        }
        // Even if mixed with libc.so.6, Bionic takes precedence (fail closed!)
        let hybrid = build_minimal_test_elf64_so(EM_AARCH64, &["libc.so.6", "liblog.so"]);
        assert_eq!(
            classify_driver_so_bytes(&hybrid, EM_AARCH64),
            DriverElfClass::AndroidBionic
        );
    }

    #[test]
    fn rejects_wrong_arch_and_invalid_bytes() {
        let arm_so = build_minimal_test_elf64_so(EM_AARCH64, &["libc.so.6"]);
        assert_eq!(
            classify_driver_so_bytes(&arm_so, EM_X86_64),
            DriverElfClass::WrongArch(EM_AARCH64)
        );
        assert_eq!(
            classify_driver_so_bytes(b"ELF_MOCK", EM_AARCH64),
            DriverElfClass::InvalidElf
        );
        assert_eq!(
            classify_driver_so_bytes(&[], EM_AARCH64),
            DriverElfClass::InvalidElf
        );
        // No recognized libc -> fail closed
        let no_libc = build_minimal_test_elf64_so(EM_AARCH64, &["libz.so.1"]);
        assert_eq!(
            classify_driver_so_bytes(&no_libc, EM_AARCH64),
            DriverElfClass::InvalidElf
        );
    }

    #[test]
    fn pt_dynamic_fallback_works_when_section_headers_stripped() {
        let glibc_stripped =
            build_minimal_test_elf64_so_opts(EM_AARCH64, &["libzstd.so.1", "libc.so.6"], false, 0x10000);
        assert_eq!(
            classify_driver_so_bytes(&glibc_stripped, EM_AARCH64),
            DriverElfClass::LinuxGlibc
        );
        let bionic_stripped =
            build_minimal_test_elf64_so_opts(EM_AARCH64, &["liblog.so", "libc.so"], false, 0x20000);
        assert_eq!(
            classify_driver_so_bytes(&bionic_stripped, EM_AARCH64),
            DriverElfClass::AndroidBionic
        );
    }

    #[test]
    fn detect_guest_libc_prefers_musl_over_gcompat_and_handles_unknown() {
        #[cfg(target_arch = "aarch64")]
        let (arch, triplet) = ("aarch64", "aarch64-linux-gnu");
        #[cfg(target_arch = "x86_64")]
        let (arch, triplet) = ("x86_64", "x86_64-linux-gnu");

        let base = std::env::temp_dir().join(format!("aegis_libc_ut_{}", std::process::id()));
        let _ = fs::remove_dir_all(&base);

        // 1. Empty rootfs -> Unknown (fail-closed)
        let empty = base.join("empty");
        fs::create_dir_all(&empty).unwrap();
        assert_eq!(detect_guest_libc(&empty), GuestLibc::Unknown);

        // 2. Directory decoy named libc.so.6 must not match
        fs::create_dir_all(empty.join("lib/libc.so.6")).unwrap();
        assert_eq!(detect_guest_libc(&empty), GuestLibc::Unknown);

        // 3. Debian/Ubuntu multiarch glibc rootfs
        let debian = base.join("debian");
        fs::create_dir_all(debian.join(format!("usr/lib/{triplet}"))).unwrap();
        fs::write(debian.join(format!("usr/lib/{triplet}/libc.so.6")), b"").unwrap();
        assert_eq!(detect_guest_libc(&debian), GuestLibc::Glibc);

        // 4. Alpine musl rootfs WITH gcompat (/lib/libc.so.6 ALSO present) -> MUST select Musl!
        let alpine_gcompat = base.join("alpine_gcompat");
        fs::create_dir_all(alpine_gcompat.join("lib")).unwrap();
        fs::write(
            alpine_gcompat.join(format!("lib/ld-musl-{arch}.so.1")),
            b"",
        )
        .unwrap();
        fs::write(alpine_gcompat.join("lib/libc.so.6"), b"").unwrap();
        assert_eq!(detect_guest_libc(&alpine_gcompat), GuestLibc::Musl);

        // 5. Merged-/usr musl rootfs (only usr/lib/libc.musl-<arch>.so.1)
        let musl_usr = base.join("musl_usr");
        fs::create_dir_all(musl_usr.join("usr/lib")).unwrap();
        fs::write(
            musl_usr.join(format!("usr/lib/libc.musl-{arch}.so.1")),
            b"",
        )
        .unwrap();
        assert_eq!(detect_guest_libc(&musl_usr), GuestLibc::Musl);

        // 6. Vulkan loader probe across standard paths
        assert!(!guest_has_vulkan_loader(&debian));
        fs::write(
            debian.join(format!("usr/lib/{triplet}/libvulkan.so.1")),
            b"",
        )
        .unwrap();
        assert!(guest_has_vulkan_loader(&debian));

        assert!(!guest_has_vulkan_loader(&alpine_gcompat));
        fs::create_dir_all(alpine_gcompat.join("usr/lib")).unwrap();
        fs::write(alpine_gcompat.join("usr/lib/libvulkan.so.1"), b"").unwrap();
        assert!(guest_has_vulkan_loader(&alpine_gcompat));

        let _ = fs::remove_dir_all(&base);
    }
}
