//! Pure-Rust binary `IPT_SO_SET_REPLACE` / `IP6T_SO_SET_REPLACE` installer for the single-table
//! `mangle PREROUTING TPROXY` (rev=1) ruleset inside an isolated `CLONE_NEWNET` (zero external
//! `/system/bin/iptables` binaries).
//!
//! Layout and offsets are verified 1:1 against Android NDK r28c UAPI headers (`x_tables.h`,
//! `xt_TPROXY.h`, `ip_tables.h`, `ip6_tables.h`) on `aarch64-linux-android33` and
//! `x86_64-linux-android33`.

use std::io;
use std::mem::{align_of, size_of};
use std::os::unix::io::{AsRawFd, FromRawFd, OwnedFd};

use super::netlink::assert_not_host_netns;
use super::{TUN_GUEST_IPV4, TUN_GUEST_IPV6};

pub(crate) const NF_INET_PRE_ROUTING: usize = 0;
pub(crate) const NF_INET_NUMHOOKS: usize = 5;
pub(crate) const XT_RETURN: i32 = -5; // -NF_REPEAT - 1
pub(crate) const VERDICT_DROP: i32 = -1; // -NF_DROP - 1
pub(crate) const VERDICT_ACCEPT: i32 = -2; // -NF_ACCEPT - 1
pub(crate) const IP6T_F_PROTO: u8 = 0x01;

const IPT_SO_SET_REPLACE: libc::c_int = 64;
const IPT_SO_GET_INFO: libc::c_int = 64;
const IPT_SO_GET_REVISION_TARGET: libc::c_int = 67;
const IP6T_SO_SET_REPLACE: libc::c_int = 64;
const IP6T_SO_GET_INFO: libc::c_int = 64;
const IP6T_SO_GET_REVISION_TARGET: libc::c_int = 69;
const XT_ALIGNTO: usize = align_of::<u64>();

#[inline]
pub(crate) const fn xt_align(len: usize) -> usize {
    (len + XT_ALIGNTO - 1) & !(XT_ALIGNTO - 1)
}

#[repr(C)]
#[derive(Clone, Copy, Default)]
pub(crate) struct XtCounters {
    pub pcnt: u64,
    pub bcnt: u64,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(crate) struct XtGetRevision {
    pub name: [u8; 29],
    pub revision: u8,
}

#[repr(C, align(8))]
#[derive(Clone, Copy)]
pub(crate) struct XtEntryTarget {
    pub target_size: u16,
    pub name: [u8; 29],
    pub revision: u8,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(crate) struct XtStandardTarget {
    pub target: XtEntryTarget,
    pub verdict: i32,
    pub _pad: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(crate) struct XtErrorTarget {
    pub target: XtEntryTarget,
    pub errorname: [u8; 30],
    pub _pad: [u8; 2],
}

#[repr(C, align(4))]
#[derive(Clone, Copy)]
pub(crate) struct XtTproxyTargetInfoV1 {
    pub mark_mask: u32,
    pub mark_value: u32,
    pub laddr: [u8; 16],
    pub lport: [u8; 2],
    pub _pad: [u8; 2],
}

#[repr(C, align(4))]
#[derive(Clone, Copy)]
pub(crate) struct IptIp {
    pub src: [u8; 4],
    pub dst: [u8; 4],
    pub smsk: [u8; 4],
    pub dmsk: [u8; 4],
    pub iniface: [u8; 16],
    pub outiface: [u8; 16],
    pub iniface_mask: [u8; 16],
    pub outiface_mask: [u8; 16],
    pub proto: u16,
    pub flags: u8,
    pub invflags: u8,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(crate) struct IptEntry {
    pub ip: IptIp,
    pub nfcache: u32,
    pub target_offset: u16,
    pub next_offset: u16,
    pub comefrom: u32,
    pub counters: XtCounters,
}

#[repr(C, align(4))]
#[derive(Clone, Copy)]
pub(crate) struct Ip6tIp6 {
    pub src: [u8; 16],
    pub dst: [u8; 16],
    pub smsk: [u8; 16],
    pub dmsk: [u8; 16],
    pub iniface: [u8; 16],
    pub outiface: [u8; 16],
    pub iniface_mask: [u8; 16],
    pub outiface_mask: [u8; 16],
    pub proto: u16,
    pub tos: u8,
    pub flags: u8,
    pub invflags: u8,
    pub _pad: [u8; 3],
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(crate) struct Ip6tEntry {
    pub ipv6: Ip6tIp6,
    pub nfcache: u32,
    pub target_offset: u16,
    pub next_offset: u16,
    pub comefrom: u32,
    pub _pad: u32,
    pub counters: XtCounters,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(crate) struct XtGetInfo {
    pub name: [u8; 32],
    pub valid_hooks: u32,
    pub hook_entry: [u32; NF_INET_NUMHOOKS],
    pub underflow: [u32; NF_INET_NUMHOOKS],
    pub num_entries: u32,
    pub size: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(crate) struct XtReplaceHeader {
    pub name: [u8; 32],
    pub valid_hooks: u32,
    pub num_entries: u32,
    pub size: u32,
    pub hook_entry: [u32; NF_INET_NUMHOOKS],
    pub underflow: [u32; NF_INET_NUMHOOKS],
    pub num_counters: u32,
    pub counters: *mut XtCounters,
}

const _: () = {
    assert!(size_of::<XtCounters>() == 16);
    assert!(size_of::<XtGetRevision>() == 30);
    assert!(size_of::<XtEntryTarget>() == 32);
    assert!(size_of::<XtStandardTarget>() == 40);
    assert!(size_of::<XtErrorTarget>() == 64);
    assert!(size_of::<XtTproxyTargetInfoV1>() == 28);
    assert!(size_of::<IptIp>() == 84);
    assert!(size_of::<IptEntry>() == 112);
    assert!(size_of::<Ip6tIp6>() == 136);
    assert!(size_of::<Ip6tEntry>() == 168);
    assert!(size_of::<XtGetInfo>() == 84);
    assert!(size_of::<XtReplaceHeader>() == 96);
    assert!(xt_align(size_of::<IptEntry>()) == 112);
    assert!(xt_align(size_of::<Ip6tEntry>()) == 168);
    assert!(xt_align(size_of::<XtStandardTarget>()) == 40);
    assert!(xt_align(size_of::<XtErrorTarget>()) == 64);
    assert!(xt_align(size_of::<XtEntryTarget>() + size_of::<XtTproxyTargetInfoV1>()) == 64);
};

/// 8-byte-aligned serialized `{ipt,ip6t}_replace` payload ready for `setsockopt(SO_SET_REPLACE)`.
pub(crate) struct BuiltReplace {
    pub words: Vec<u64>,
    pub byte_len: usize,
    #[cfg_attr(not(test), allow(dead_code))]
    pub num_entries: u32,
    #[cfg_attr(not(test), allow(dead_code))]
    pub entries_size: u32,
    #[cfg_attr(not(test), allow(dead_code))]
    pub hook_entry: [u32; NF_INET_NUMHOOKS],
    #[cfg_attr(not(test), allow(dead_code))]
    pub underflow: [u32; NF_INET_NUMHOOKS],
}

impl BuiltReplace {
    #[cfg(test)]
    pub(crate) fn as_bytes(&self) -> &[u8] {
        // SAFETY: `self.words` holds `self.words.len() * 8 >= self.byte_len` initialized bytes.
        unsafe { std::slice::from_raw_parts(self.words.as_ptr().cast::<u8>(), self.byte_len) }
    }
}

fn copy_name<const N: usize>(s: &str) -> [u8; N] {
    let mut out = [0u8; N];
    let n = s.len().min(N.saturating_sub(1));
    out[..n].copy_from_slice(&s.as_bytes()[..n]);
    out
}

fn write_struct<T: Copy>(buf: &mut [u8], offset: usize, val: &T) {
    let sz = size_of::<T>();
    if offset + sz > buf.len() {
        return;
    }
    // SAFETY: `val` is a `Copy` `#[repr(C)]` struct with explicit padding (no uninit holes)
    // and `buf[offset..offset + sz]` is valid writable memory disjoint from `val`.
    unsafe {
        std::ptr::copy_nonoverlapping((val as *const T).cast::<u8>(), buf.as_mut_ptr().add(offset), sz);
    }
}

fn make_std_target(verdict: i32) -> XtStandardTarget {
    XtStandardTarget {
        target: XtEntryTarget {
            target_size: xt_align(size_of::<XtStandardTarget>()) as u16,
            name: [0; 29],
            revision: 0,
        },
        verdict,
        _pad: 0,
    }
}

fn make_error_target() -> XtErrorTarget {
    XtErrorTarget {
        target: XtEntryTarget {
            target_size: xt_align(size_of::<XtErrorTarget>()) as u16,
            name: copy_name("ERROR"),
            revision: 0,
        },
        errorname: copy_name("ERROR"),
        _pad: [0; 2],
    }
}

fn write_tproxy_target(raw: &mut [u8], target_off: usize, laddr: [u8; 16], port: u16) {
    let hdr = XtEntryTarget {
        target_size: xt_align(size_of::<XtEntryTarget>() + size_of::<XtTproxyTargetInfoV1>()) as u16,
        name: copy_name("TPROXY"),
        revision: 1,
    };
    let info = XtTproxyTargetInfoV1 {
        mark_mask: 0,
        mark_value: 0,
        laddr,
        lport: port.to_be_bytes(),
        _pad: [0; 2],
    };
    write_struct(raw, target_off, &hdr);
    write_struct(raw, target_off + size_of::<XtEntryTarget>(), &info);
}

fn zero_ipt_entry(next_offset: usize) -> IptEntry {
    IptEntry {
        ip: IptIp {
            src: [0; 4], dst: [0; 4], smsk: [0; 4], dmsk: [0; 4],
            iniface: [0; 16], outiface: [0; 16], iniface_mask: [0; 16], outiface_mask: [0; 16],
            proto: 0, flags: 0, invflags: 0,
        },
        nfcache: 0,
        target_offset: xt_align(size_of::<IptEntry>()) as u16,
        next_offset: next_offset as u16,
        comefrom: 0,
        counters: XtCounters::default(),
    }
}

fn zero_ip6t_entry(next_offset: usize) -> Ip6tEntry {
    Ip6tEntry {
        ipv6: Ip6tIp6 {
            src: [0; 16], dst: [0; 16], smsk: [0; 16], dmsk: [0; 16],
            iniface: [0; 16], outiface: [0; 16], iniface_mask: [0; 16], outiface_mask: [0; 16],
            proto: 0, tos: 0, flags: 0, invflags: 0, _pad: [0; 3],
        },
        nfcache: 0,
        target_offset: xt_align(size_of::<Ip6tEntry>()) as u16,
        next_offset: next_offset as u16,
        comefrom: 0,
        _pad: 0,
        counters: XtCounters::default(),
    }
}

struct ReplaceLayout {
    sz_ent: usize,
    sz_std: usize,
    sz_tp: usize,
    sz_err: usize,
    entries_size: usize,
    num_entries: u32,
    byte_len: usize,
}

fn compute_layout(valid_hooks: u32, entry_size: usize, label: &str) -> Result<ReplaceLayout, String> {
    if (valid_hooks & (1u32 << NF_INET_PRE_ROUTING)) == 0 {
        return Err(format!("mangle {label} table missing NF_INET_PRE_ROUTING hook"));
    }
    let sz_ent = xt_align(entry_size);
    let sz_std = sz_ent + xt_align(size_of::<XtStandardTarget>());
    let sz_tp = sz_ent + xt_align(size_of::<XtEntryTarget>() + size_of::<XtTproxyTargetInfoV1>());
    let sz_err = sz_ent + xt_align(size_of::<XtErrorTarget>());
    let active_hooks = (0..NF_INET_NUMHOOKS).filter(|&h| (valid_hooks & (1u32 << h)) != 0).count();
    let entries_size = 3 * sz_std + 2 * sz_tp + active_hooks * sz_std + sz_err;
    let num_entries = 5u32 + (active_hooks as u32) + 1;
    let byte_len = size_of::<XtReplaceHeader>() + entries_size;
    Ok(ReplaceLayout { sz_ent, sz_std, sz_tp, sz_err, entries_size, num_entries, byte_len })
}

fn finalize_replace(
    mut words: Vec<u64>,
    lay: ReplaceLayout,
    valid_hooks: u32,
    orig_num_entries: u32,
    counters_ptr: *mut XtCounters,
    hook_entry: [u32; NF_INET_NUMHOOKS],
    underflow: [u32; NF_INET_NUMHOOKS],
) -> BuiltReplace {
    {
        // SAFETY: `words` is exclusively owned with byte capacity `words.len() * 8 >= lay.byte_len`.
        let raw = unsafe { std::slice::from_raw_parts_mut(words.as_mut_ptr().cast::<u8>(), lay.byte_len) };
        write_struct(
            raw,
            0,
            &XtReplaceHeader {
                name: copy_name("mangle"),
                valid_hooks,
                num_entries: lay.num_entries,
                size: lay.entries_size as u32,
                hook_entry,
                underflow,
                num_counters: orig_num_entries,
                counters: counters_ptr,
            },
        );
    }
    BuiltReplace {
        words,
        byte_len: lay.byte_len,
        num_entries: lay.num_entries,
        entries_size: lay.entries_size as u32,
        hook_entry,
        underflow,
    }
}

/// Build the 8-byte-aligned `ipt_replace` blob for IPv4 `mangle PREROUTING TPROXY` (rev=1).
pub(crate) fn build_mangle_replace_v4(
    valid_hooks: u32,
    orig_num_entries: u32,
    counters_ptr: *mut XtCounters,
    tcp_port: u16,
    udp_port: u16,
) -> Result<BuiltReplace, String> {
    let lay = compute_layout(valid_hooks, size_of::<IptEntry>(), "v4")?;
    let mut words = vec![0u64; lay.byte_len.div_ceil(8)];
    let (mut hook_entry, mut underflow) = ([0u32; NF_INET_NUMHOOKS], [0u32; NF_INET_NUMHOOKS]);
    {
        // SAFETY: `words` is exclusively owned with byte capacity `words.len() * 8 >= lay.byte_len`.
        let raw = unsafe { std::slice::from_raw_parts_mut(words.as_mut_ptr().cast::<u8>(), lay.byte_len) };
        let base = size_of::<XtReplaceHeader>();
        let mut off = 0usize;
        let mut lo_laddr = [0u8; 16];
        lo_laddr[0..4].copy_from_slice(&[127, 0, 0, 1]);

        for h in 0..NF_INET_NUMHOOKS {
            if (valid_hooks & (1u32 << h)) == 0 { continue; }
            hook_entry[h] = off as u32;
            if h == NF_INET_PRE_ROUTING {
                // Rule 1: -d 127.0.0.0/8 -j RETURN
                let mut e1 = zero_ipt_entry(lay.sz_std);
                e1.ip.dst = [127, 0, 0, 0];
                e1.ip.dmsk = [255, 0, 0, 0];
                write_struct(raw, base + off, &e1);
                write_struct(raw, base + off + lay.sz_ent, &make_std_target(XT_RETURN));
                off += lay.sz_std;
                // Rule 2: -d 10.88.0.2/32 -j RETURN
                let mut e2 = zero_ipt_entry(lay.sz_std);
                e2.ip.dst = TUN_GUEST_IPV4;
                e2.ip.dmsk = [255; 4];
                write_struct(raw, base + off, &e2);
                write_struct(raw, base + off + lay.sz_ent, &make_std_target(XT_RETURN));
                off += lay.sz_std;
                // Rule 3: -p icmp -j DROP
                let mut e3 = zero_ipt_entry(lay.sz_std);
                e3.ip.proto = libc::IPPROTO_ICMP as u16;
                write_struct(raw, base + off, &e3);
                write_struct(raw, base + off + lay.sz_ent, &make_std_target(VERDICT_DROP));
                off += lay.sz_std;
                // Rule 4 & 5: -s 10.88.0.2/32 -p {tcp,udp} -j TPROXY --on-ip 127.0.0.1
                for (proto, port) in [(libc::IPPROTO_TCP as u16, tcp_port), (libc::IPPROTO_UDP as u16, udp_port)] {
                    let mut e = zero_ipt_entry(lay.sz_tp);
                    e.ip.src = TUN_GUEST_IPV4;
                    e.ip.smsk = [255; 4];
                    e.ip.proto = proto;
                    write_struct(raw, base + off, &e);
                    write_tproxy_target(raw, base + off + lay.sz_ent, lo_laddr, port);
                    off += lay.sz_tp;
                }
            }
            underflow[h] = off as u32;
            write_struct(raw, base + off, &zero_ipt_entry(lay.sz_std));
            write_struct(raw, base + off + lay.sz_ent, &make_std_target(VERDICT_ACCEPT));
            off += lay.sz_std;
        }
        write_struct(raw, base + off, &zero_ipt_entry(lay.sz_err));
        write_struct(raw, base + off + lay.sz_ent, &make_error_target());
        off += lay.sz_err;
        if off != lay.entries_size {
            return Err(format!("internal ipt_replace v4 size mismatch: {off} != {}", lay.entries_size));
        }
    }
    Ok(finalize_replace(words, lay, valid_hooks, orig_num_entries, counters_ptr, hook_entry, underflow))
}

/// Build the 8-byte-aligned `ip6t_replace` blob for IPv6 `mangle PREROUTING TPROXY` (rev=1).
pub(crate) fn build_mangle_replace_v6(
    valid_hooks: u32,
    orig_num_entries: u32,
    counters_ptr: *mut XtCounters,
    tcp_port: u16,
    udp_port: u16,
) -> Result<BuiltReplace, String> {
    let lay = compute_layout(valid_hooks, size_of::<Ip6tEntry>(), "v6")?;
    let mut words = vec![0u64; lay.byte_len.div_ceil(8)];
    let (mut hook_entry, mut underflow) = ([0u32; NF_INET_NUMHOOKS], [0u32; NF_INET_NUMHOOKS]);
    {
        // SAFETY: `words` is exclusively owned with byte capacity `words.len() * 8 >= lay.byte_len`.
        let raw = unsafe { std::slice::from_raw_parts_mut(words.as_mut_ptr().cast::<u8>(), lay.byte_len) };
        let base = size_of::<XtReplaceHeader>();
        let mut off = 0usize;
        let v6_lo: [u8; 16] = [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1];
        let v6_mask128: [u8; 16] = [0xff; 16];

        for h in 0..NF_INET_NUMHOOKS {
            if (valid_hooks & (1u32 << h)) == 0 { continue; }
            hook_entry[h] = off as u32;
            if h == NF_INET_PRE_ROUTING {
                // Rule 1: -d ::1/128 -j RETURN
                let mut e1 = zero_ip6t_entry(lay.sz_std);
                e1.ipv6.dst = v6_lo;
                e1.ipv6.dmsk = v6_mask128;
                write_struct(raw, base + off, &e1);
                write_struct(raw, base + off + lay.sz_ent, &make_std_target(XT_RETURN));
                off += lay.sz_std;
                // Rule 2: -d fd88:ae61::2/128 -j RETURN
                let mut e2 = zero_ip6t_entry(lay.sz_std);
                e2.ipv6.dst = TUN_GUEST_IPV6;
                e2.ipv6.dmsk = v6_mask128;
                write_struct(raw, base + off, &e2);
                write_struct(raw, base + off + lay.sz_ent, &make_std_target(XT_RETURN));
                off += lay.sz_std;
                // Rule 3: -p ipv6-icmp (IP6T_F_PROTO) -j DROP
                let mut e3 = zero_ip6t_entry(lay.sz_std);
                e3.ipv6.proto = libc::IPPROTO_ICMPV6 as u16;
                e3.ipv6.flags |= IP6T_F_PROTO;
                write_struct(raw, base + off, &e3);
                write_struct(raw, base + off + lay.sz_ent, &make_std_target(VERDICT_DROP));
                off += lay.sz_std;
                // Rule 4 & 5: -s fd88:ae61::2/128 -p {tcp,udp} (IP6T_F_PROTO) -j TPROXY --on-ip ::1
                for (proto, port) in [(libc::IPPROTO_TCP as u16, tcp_port), (libc::IPPROTO_UDP as u16, udp_port)] {
                    let mut e = zero_ip6t_entry(lay.sz_tp);
                    e.ipv6.src = TUN_GUEST_IPV6;
                    e.ipv6.smsk = v6_mask128;
                    e.ipv6.proto = proto;
                    e.ipv6.flags |= IP6T_F_PROTO;
                    write_struct(raw, base + off, &e);
                    write_tproxy_target(raw, base + off + lay.sz_ent, v6_lo, port);
                    off += lay.sz_tp;
                }
            }
            underflow[h] = off as u32;
            write_struct(raw, base + off, &zero_ip6t_entry(lay.sz_std));
            write_struct(raw, base + off + lay.sz_ent, &make_std_target(VERDICT_ACCEPT));
            off += lay.sz_std;
        }
        write_struct(raw, base + off, &zero_ip6t_entry(lay.sz_err));
        write_struct(raw, base + off + lay.sz_ent, &make_error_target());
        off += lay.sz_err;
        if off != lay.entries_size {
            return Err(format!("internal ip6t_replace v6 size mismatch: {off} != {}", lay.entries_size));
        }
    }
    Ok(finalize_replace(words, lay, valid_hooks, orig_num_entries, counters_ptr, hook_entry, underflow))
}

fn install_mangle_tproxy_inner(is_v6: bool, tcp_port: u16, udp_port: u16) -> Result<(), String> {
    assert_not_host_netns()?;
    let (family, level, opt_rev, opt_info, opt_set, label) = if is_v6 {
        (libc::AF_INET6, libc::IPPROTO_IPV6, IP6T_SO_GET_REVISION_TARGET, IP6T_SO_GET_INFO, IP6T_SO_SET_REPLACE, "v6")
    } else {
        (libc::AF_INET, libc::IPPROTO_IP, IPT_SO_GET_REVISION_TARGET, IPT_SO_GET_INFO, IPT_SO_SET_REPLACE, "v4")
    };
    // SAFETY: `socket(family, SOCK_RAW | SOCK_CLOEXEC, IPPROTO_RAW)` takes scalar constants only.
    let raw_fd = unsafe { libc::socket(family, libc::SOCK_RAW | libc::SOCK_CLOEXEC, libc::IPPROTO_RAW) };
    if raw_fd < 0 {
        return Err(format!("raw socket ({label}) failed: {}", io::Error::last_os_error()));
    }
    // SAFETY: `raw_fd >= 0` is a newly created exclusively owned socket FD.
    let fd = unsafe { OwnedFd::from_raw_fd(raw_fd) };

    let mut rev = XtGetRevision { name: copy_name("TPROXY"), revision: 1 };
    let mut rev_len = size_of::<XtGetRevision>() as libc::socklen_t;
    // SAFETY: `fd` is valid and `rev` is writable storage of size `rev_len`.
    if unsafe { libc::getsockopt(fd.as_raw_fd(), level, opt_rev, (&mut rev as *mut XtGetRevision).cast(), &mut rev_len) } != 0 {
        return Err(format!("TPROXY rev=1 probe ({label}) failed: {}", io::Error::last_os_error()));
    }

    let mut info = XtGetInfo {
        name: copy_name("mangle"),
        valid_hooks: 0,
        hook_entry: [0; NF_INET_NUMHOOKS],
        underflow: [0; NF_INET_NUMHOOKS],
        num_entries: 0,
        size: 0,
    };
    let mut info_len = size_of::<XtGetInfo>() as libc::socklen_t;
    // SAFETY: `fd` is valid and `info` has exact byte size `info_len`.
    if unsafe { libc::getsockopt(fd.as_raw_fd(), level, opt_info, (&mut info as *mut XtGetInfo).cast(), &mut info_len) } != 0 {
        return Err(format!("SO_GET_INFO(mangle {label}) failed: {}", io::Error::last_os_error()));
    }

    let mut counters = vec![XtCounters::default(); (info.num_entries as usize).max(1)];
    let repl = if is_v6 {
        build_mangle_replace_v6(info.valid_hooks, info.num_entries, counters.as_mut_ptr(), tcp_port, udp_port)?
    } else {
        build_mangle_replace_v4(info.valid_hooks, info.num_entries, counters.as_mut_ptr(), tcp_port, udp_port)?
    };

    assert_not_host_netns()?;
    // SAFETY: `fd` is valid, `repl.words` is 8-byte aligned with `repl.byte_len` bytes, and
    // `counters` remains live for the duration of `setsockopt`.
    if unsafe { libc::setsockopt(fd.as_raw_fd(), level, opt_set, repl.words.as_ptr().cast(), repl.byte_len as _) } != 0 {
        return Err(format!("SO_SET_REPLACE(mangle {label}) failed: {}", io::Error::last_os_error()));
    }
    Ok(())
}

pub(crate) fn install_mangle_tproxy_v4(tcp_port: u16, udp_port: u16) -> Result<(), String> {
    install_mangle_tproxy_inner(false, tcp_port, udp_port)
}

pub(crate) fn install_mangle_tproxy_v6(tcp_port: u16, udp_port: u16) -> Result<(), String> {
    install_mangle_tproxy_inner(true, tcp_port, udp_port)
}
