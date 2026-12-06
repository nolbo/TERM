//! Recognition of the procfs entries whose contents name host paths.

/// A procfs symbolic link the engine must answer in guest terms.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Magic<'a> {
    /// `/proc/<pid>/exe`; the process id is given as written.
    Exe(&'a [u8]),
    /// `cwd`, `root` or `fd/<n>`: the kernel names a host path (or
    /// something that is not a path at all, such as `pipe:[1]`).
    HostPath,
}

fn is_number(bytes: &[u8]) -> bool {
    !bytes.is_empty() && bytes.iter().all(u8::is_ascii_digit)
}

/// Classifies a canonical guest path below `/proc`.
///
/// `self` and `thread-self` are ordinary symbolic links to numbers, so by
/// the time a path is canonical only numeric directories remain.
pub fn classify(guest: &[u8]) -> Option<Magic<'_>> {
    let rest = guest.strip_prefix(b"/proc/")?;
    let mut parts = rest.split(|byte| *byte == b'/');
    let pid = parts.next()?;
    if !is_number(pid) {
        return None;
    }
    let mut name = parts.next()?;
    if name == b"task" {
        if !is_number(parts.next()?) {
            return None;
        }
        name = parts.next()?;
    }
    let magic = match name {
        b"exe" => Magic::Exe(pid),
        b"cwd" | b"root" => Magic::HostPath,
        b"fd" => {
            if !is_number(parts.next()?) {
                return None;
            }
            Magic::HostPath
        }
        _ => return None,
    };
    parts.next().is_none().then_some(magic)
}

/// Parses a decimal process id.
pub fn parse_pid(bytes: &[u8]) -> Option<i32> {
    if !is_number(bytes) || bytes.len() > 9 {
        return None;
    }
    Some(bytes.iter().fold(0, |value, digit| value * 10 + (digit - b'0') as i32))
}

/// The parent pid in the text of `/proc/<pid>/stat`: "pid (comm) state
/// ppid ...", where comm may hold spaces and parentheses but ends at the
/// last closing one.
pub fn parent_in_stat(stat: &[u8]) -> Option<i32> {
    let close = stat.iter().rposition(|byte| *byte == b')')?;
    let mut fields = stat[close + 1..].split(|byte| *byte == b' ').filter(|field| !field.is_empty());
    fields.next()?;
    parse_pid(fields.next()?)
}

/// Whether a host path names the status file of a process or thread:
/// `/proc/<pid>/status` or `/proc/<pid>/task/<tid>/status`.
pub fn is_status(host: &[u8]) -> bool {
    let Some(rest) = host.strip_prefix(b"/proc/") else { return false };
    let parts: [&[u8]; 4] = {
        let mut split = rest.split(|byte| *byte == b'/');
        [split.next().unwrap_or(b""), split.next().unwrap_or(b""), split.next().unwrap_or(b""), split.next().unwrap_or(b"")]
    };
    let extra = rest.split(|byte| *byte == b'/').count();
    match extra {
        2 => is_number(parts[0]) && parts[1] == b"status",
        4 => is_number(parts[0]) && parts[1] == b"task" && is_number(parts[2]) && parts[3] == b"status",
        _ => false,
    }
}

/// The number on the line `<field>\t<number>` of a status text.
pub fn status_number(text: &[u8], field: &[u8]) -> Option<i32> {
    text.split(|byte| *byte == b'\n').find_map(|line| {
        let value = line.strip_prefix(field)?.strip_prefix(b":")?;
        let start = value.iter().position(|byte| *byte != b'\t' && *byte != b' ')?;
        let end = value[start..].iter().position(|byte| !byte.is_ascii_digit()).map_or(value.len(), |at| start + at);
        parse_pid(&value[start..end])
    })
}

/// The hexadecimal mask on the line `<field>:` of a status text.
pub fn status_mask(text: &[u8], field: &[u8]) -> Option<u64> {
    text.split(|byte| *byte == b'\n').find_map(|line| {
        let value = line.strip_prefix(field)?.strip_prefix(b":")?;
        let digits: &[u8] = value.trim_ascii();
        if digits.is_empty() || digits.len() > 16 || !digits.iter().all(u8::is_ascii_hexdigit) {
            return None;
        }
        Some(digits.iter().fold(0u64, |acc, digit| acc << 4 | (*digit as char).to_digit(16).unwrap_or(0) as u64))
    })
}

/// What a status file shows of a process's identity and signal state,
/// in the guest's terms.
pub struct StatusView<'a> {
    /// Real, effective, saved and file-system user ids.
    pub uids: [u32; 4],
    pub gids: [u32; 4],
    pub groups: &'a [u32],
    /// Inheritable, permitted, effective, bounding and ambient sets.
    pub caps: [u64; 5],
    pub sig_ign: u64,
    pub sig_cgt: u64,
    pub no_new_privs: bool,
    /// The blocked mask, when the text was not made in the thread's own
    /// guest context.
    pub sig_blk: Option<u64>,
}

struct Out<'a> {
    buf: &'a mut [u8],
    len: usize,
}

impl Out<'_> {
    fn put(&mut self, bytes: &[u8]) -> Option<()> {
        let end = self.len.checked_add(bytes.len())?;
        self.buf.get_mut(self.len..end)?.copy_from_slice(bytes);
        self.len = end;
        Some(())
    }
    fn decimal(&mut self, mut value: u64) -> Option<()> {
        let mut digits = [0u8; 20];
        let mut at = digits.len();
        loop {
            at -= 1;
            digits[at] = b'0' + (value % 10) as u8;
            value /= 10;
            if value == 0 {
                break;
            }
        }
        self.put(&digits[at..])
    }
    fn hex(&mut self, value: u64) -> Option<()> {
        let mut digits = [0u8; 16];
        for (index, slot) in digits.iter_mut().enumerate() {
            *slot = b"0123456789abcdef"[((value >> (4 * (15 - index))) & 0xf) as usize];
        }
        self.put(&digits)
    }
    fn ids(&mut self, ids: [u32; 4]) -> Option<()> {
        for (index, id) in ids.iter().enumerate() {
            if index > 0 {
                self.put(b"\t")?;
            }
            self.decimal(*id as u64)?;
        }
        Some(())
    }
}

/// Copies a status text to `out` with the lines `view` describes put in
/// the kernel's format. Returns the new length, or `None` when it does
/// not fit.
pub fn rewrite_status(text: &[u8], view: &StatusView, out: &mut [u8]) -> Option<usize> {
    let mut out = Out { buf: out, len: 0 };
    for line in text.split_inclusive(|byte| *byte == b'\n') {
        let body = line.strip_suffix(b"\n").unwrap_or(line);
        let field = body.iter().position(|byte| *byte == b':').map_or(&b""[..], |at| &body[..at]);
        let written = match field {
            b"Uid" => out.put(b"Uid:\t").and_then(|_| out.ids(view.uids)),
            b"Gid" => out.put(b"Gid:\t").and_then(|_| out.ids(view.gids)),
            b"Groups" => out.put(b"Groups:\t").and_then(|_| {
                for (index, group) in view.groups.iter().enumerate() {
                    if index > 0 {
                        out.put(b" ")?;
                    }
                    out.decimal(*group as u64)?;
                }
                // The kernel ends the line with a space.
                out.put(b" ")
            }),
            b"CapInh" | b"CapPrm" | b"CapEff" | b"CapBnd" | b"CapAmb" => {
                let index = [&b"CapInh"[..], b"CapPrm", b"CapEff", b"CapBnd", b"CapAmb"].iter().position(|name| *name == field)?;
                out.put(field).and_then(|_| out.put(b":\t")).and_then(|_| out.hex(view.caps[index]))
            }
            b"SigIgn" => out.put(b"SigIgn:\t").and_then(|_| out.hex(view.sig_ign)),
            b"SigCgt" => out.put(b"SigCgt:\t").and_then(|_| out.hex(view.sig_cgt)),
            b"SigBlk" if view.sig_blk.is_some() => out.put(b"SigBlk:\t").and_then(|_| out.hex(view.sig_blk.unwrap_or(0))),
            b"NoNewPrivs" => out.put(b"NoNewPrivs:\t").and_then(|_| out.decimal(view.no_new_privs as u64)),
            _ => {
                out.put(line)?;
                continue;
            }
        };
        written?;
        if line.ends_with(b"\n") {
            out.put(b"\n")?;
        }
    }
    Some(out.len)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn finds_status_files_and_their_fields() {
        for good in ["/proc/12/status", "/proc/12/task/13/status"] {
            assert!(is_status(good.as_bytes()), "{good}");
        }
        for bad in ["/proc/self/status", "/proc/12/stat", "/proc/12/task/status", "/proc/12/task/x/status", "/proc/12/status/x", "/procx/12/status", "/proc/status"] {
            assert!(!is_status(bad.as_bytes()), "{bad}");
        }
        let text = b"Name:\tsh\nTgid:\t4711\nPid:\t4712\nSigIgn:\t0000000000001000\nNoNewPrivs:\t1\n";
        assert_eq!(status_number(text, b"Tgid"), Some(4711));
        assert_eq!(status_number(text, b"Pid"), Some(4712));
        assert_eq!(status_number(text, b"PPid"), None);
        assert_eq!(status_mask(text, b"SigIgn"), Some(0x1000));
        assert_eq!(status_mask(text, b"SigCgt"), None);
    }

    #[test]
    fn status_lines_are_rewritten_in_the_kernel_format() {
        let text = b"Name:\tsh\nUid:\t1004\t1004\t1004\t1004\nGid:\t1004\t1004\t1004\t1004\nGroups:\t27 1004 \nSigBlk:\t0000000000000001\nSigIgn:\t0000000000001000\nSigCgt:\t0000000000004002\nCapInh:\t0000000000000000\nCapPrm:\t0000000000000000\nCapEff:\t0000000000000000\nCapBnd:\t000001ffffffffff\nCapAmb:\t0000000000000000\nNoNewPrivs:\t1\nSeccomp:\t2\n";
        let view = StatusView {
            uids: [1000, 0, 0, 0],
            gids: [100, 100, 100, 100],
            groups: &[],
            caps: [0, 0x1ffffffffff, 0x1ffffffffff, 0x1fffffffffe, 0],
            sig_ign: 0x8,
            sig_cgt: 0x10002,
            no_new_privs: false,
            sig_blk: None,
        };
        let mut out = [0u8; 1024];
        let len = rewrite_status(text, &view, &mut out).unwrap();
        let expected = b"Name:\tsh\nUid:\t1000\t0\t0\t0\nGid:\t100\t100\t100\t100\nGroups:\t \nSigBlk:\t0000000000000001\nSigIgn:\t0000000000000008\nSigCgt:\t0000000000010002\nCapInh:\t0000000000000000\nCapPrm:\t000001ffffffffff\nCapEff:\t000001ffffffffff\nCapBnd:\t000001fffffffffe\nCapAmb:\t0000000000000000\nNoNewPrivs:\t0\nSeccomp:\t2\n";
        assert_eq!(std::str::from_utf8(&out[..len]).unwrap(), std::str::from_utf8(expected).unwrap());
        let view = StatusView { groups: &[0, 27], sig_blk: Some(0x10000), ..view };
        let len = rewrite_status(text, &view, &mut out).unwrap();
        let text_out = std::str::from_utf8(&out[..len]).unwrap();
        assert!(text_out.contains("Groups:\t0 27 \n") && text_out.contains("SigBlk:\t0000000000010000\n"));
        assert_eq!(rewrite_status(text, &view, &mut out[..40]), None);
    }


    #[test]
    fn finds_the_parent_in_a_stat_line() {
        assert_eq!(parent_in_stat(b"42 (sh) S 7 42 42 0 -1"), Some(7));
        assert_eq!(parent_in_stat(b"42 (a) b) (c) R 1 42"), Some(1));
        assert_eq!(parent_in_stat(b"42 (sh)"), None);
        assert_eq!(parent_in_stat(b"garbage"), None);
    }

    #[test]
    fn recognises_only_the_host_naming_links() {
        assert_eq!(classify(b"/proc/12/exe"), Some(Magic::Exe(b"12")));
        assert_eq!(classify(b"/proc/12/task/13/exe"), Some(Magic::Exe(b"12")));
        assert_eq!(classify(b"/proc/12/cwd"), Some(Magic::HostPath));
        assert_eq!(classify(b"/proc/12/root"), Some(Magic::HostPath));
        assert_eq!(classify(b"/proc/12/fd/7"), Some(Magic::HostPath));
        assert_eq!(classify(b"/proc/12/task/13/fd/7"), Some(Magic::HostPath));
        for other in ["/proc/self/exe", "/proc/12/fd", "/proc/12/fd/x", "/proc/12/exe/y", "/proc/12/maps", "/proc/cpuinfo", "/procx/1/exe", "/proc/12/fd/7/z"] {
            assert_eq!(classify(other.as_bytes()), None, "{other}");
        }
    }

    #[test]
    fn parses_process_ids() {
        assert_eq!(parse_pid(b"4711"), Some(4711));
        assert_eq!(parse_pid(b""), None);
        assert_eq!(parse_pid(b"12a"), None);
        assert_eq!(parse_pid(b"12345678901"), None);
    }
}
