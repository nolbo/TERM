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

/// Sets the `NoNewPrivs` line of a status text to `value`, in place.
/// Returns false when the text has no such line.
pub fn set_no_new_privs(text: &mut [u8], value: bool) -> bool {
    const FIELD: &[u8] = b"NoNewPrivs:";
    let mut at = 0;
    while at < text.len() {
        let end = text[at..].iter().position(|byte| *byte == b'\n').map_or(text.len(), |len| at + len);
        if text[at..end].starts_with(FIELD) {
            if let Some(digit) = text[at + FIELD.len()..end].iter().position(|byte| byte.is_ascii_digit()) {
                text[at + FIELD.len() + digit] = if value { b'1' } else { b'0' };
                return true;
            }
            return false;
        }
        at = end + 1;
    }
    false
}

/// Sets the hexadecimal mask on the line `<field>:` of a status text,
/// keeping its width. Returns false when there is no such line.
pub fn set_mask(text: &mut [u8], field: &[u8], value: u64) -> bool {
    let mut at = 0;
    while at < text.len() {
        let end = text[at..].iter().position(|byte| *byte == b'\n').map_or(text.len(), |len| at + len);
        let line = &text[at..end];
        if line.len() > field.len() && line.starts_with(field) && line[field.len()] == b':' {
            let digits = &line[field.len() + 1..];
            let Some(start) = digits.iter().position(|byte| byte.is_ascii_hexdigit()) else { return false };
            let width = digits[start..].iter().take_while(|byte| byte.is_ascii_hexdigit()).count();
            if width < 16 {
                return false;
            }
            let from = at + field.len() + 1 + start;
            for (index, slot) in text[from..from + width].iter_mut().enumerate() {
                let shift = 4 * (width - 1 - index);
                let nibble = if shift < 64 { (value >> shift) & 0xf } else { 0 };
                *slot = b"0123456789abcdef"[nibble as usize];
            }
            return true;
        }
        at = end + 1;
    }
    false
}

/// The start time, in clock ticks after boot, in the text of
/// `/proc/<pid>/stat` (its 22nd field). With the process id it names one
/// process for good, where an id alone is reused.
pub fn start_time_in_stat(stat: &[u8]) -> Option<u64> {
    let close = stat.iter().rposition(|byte| *byte == b')')?;
    let field = stat[close + 1..].split(|byte| *byte == b' ').filter(|field| !field.is_empty()).nth(19)?;
    if field.is_empty() || field.len() > 19 || !field.iter().all(u8::is_ascii_digit) {
        return None;
    }
    Some(field.iter().fold(0u64, |value, digit| value * 10 + (digit - b'0') as u64))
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
        let mut text = b"Name:\tsh\nTgid:\t4711\nPid:\t4712\nNoNewPrivs:\t1\nSeccomp:\t2\n".to_vec();
        assert_eq!(status_number(&text, b"Tgid"), Some(4711));
        assert_eq!(status_number(&text, b"Pid"), Some(4712));
        assert_eq!(status_number(&text, b"PPid"), None);
        assert!(set_no_new_privs(&mut text, false));
        assert!(text.windows(14).any(|w| w == b"NoNewPrivs:\t0\n"));
        assert!(!set_no_new_privs(&mut b"Name:\tsh\n".to_vec(), false));
        let mut masks = b"SigPnd:\t0000000000000000\nSigBlk:\tfffffffffffbfabf\n".to_vec();
        assert!(set_mask(&mut masks, b"SigBlk", 0x10002));
        assert_eq!(&masks[..], &b"SigPnd:\t0000000000000000\nSigBlk:\t0000000000010002\n"[..]);
        assert!(!set_mask(&mut masks, b"SigCgt", 1));
    }

    #[test]
    fn finds_the_start_time_in_a_stat_line() {
        let line = b"42 (a b) c) S 1 42 42 0 -1 4194560 100 0 0 0 1 2 0 0 20 0 1 0 98765 1000 10";
        assert_eq!(start_time_in_stat(line), Some(98765));
        assert_eq!(start_time_in_stat(b"42 (sh) S 1"), None);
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
