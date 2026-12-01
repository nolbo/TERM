//! `#!` script headers, following the rules of the Linux script loader.

/// Bytes of the file the kernel looks at (`BINPRM_BUF_SIZE`).
pub const HEADER_LEN: usize = 256;

/// The interpreter line of a script.
#[derive(Debug, PartialEq, Eq)]
pub struct Script<'a> {
    pub interpreter: &'a [u8],
    /// Everything after the interpreter, as a single argument.
    pub argument: Option<&'a [u8]>,
}

fn is_blank(byte: u8) -> bool {
    byte == b' ' || byte == b'\t'
}

/// Parses the first bytes of a file. Returns `None` when the file is not a
/// script or names no interpreter.
pub fn parse(header: &[u8]) -> Option<Script<'_>> {
    let line = header.strip_prefix(b"#!")?;
    let line = &line[..line.len().min(HEADER_LEN - 2)];
    let line = match line.iter().position(|byte| *byte == b'\n') {
        Some(end) => &line[..end],
        None => line,
    };
    let start = line.iter().position(|byte| !is_blank(*byte))?;
    let end = line.iter().rposition(|byte| !is_blank(*byte) && *byte != b'\r' && *byte != 0)? + 1;
    let line = &line[start..end];
    let split = line.iter().position(|byte| is_blank(*byte)).unwrap_or(line.len());
    let interpreter = &line[..split];
    let rest = &line[split..];
    let argument = rest.iter().position(|byte| !is_blank(*byte)).map(|at| &rest[at..]);
    Some(Script { interpreter, argument })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn script<'a>(interpreter: &'a str, argument: Option<&'a str>) -> Option<Script<'a>> {
        Some(Script { interpreter: interpreter.as_bytes(), argument: argument.map(str::as_bytes) })
    }

    #[test]
    fn parses_interpreter_lines() {
        assert_eq!(parse(b"#!/bin/sh\necho"), script("/bin/sh", None));
        assert_eq!(parse(b"#! /usr/bin/env  python3 -u  \nx"), script("/usr/bin/env", Some("python3 -u")));
        assert_eq!(parse(b"#!/bin/sh"), script("/bin/sh", None));
        assert_eq!(parse(b"#!\t/bin/sed -f\r\n"), script("/bin/sed", Some("-f")));
    }

    #[test]
    fn rejects_non_scripts() {
        assert_eq!(parse(b"\x7fELF"), None);
        assert_eq!(parse(b"#!\n/bin/sh"), None);
        assert_eq!(parse(b"#!   \n"), None);
        assert_eq!(parse(b"#"), None);
    }
}
