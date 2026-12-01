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

#[cfg(test)]
mod tests {
    use super::*;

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
