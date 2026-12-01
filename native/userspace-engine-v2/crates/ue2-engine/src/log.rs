//! Diagnostics on standard error, without `core::fmt`.

use crate::sys;

pub enum Arg<'a> {
    S(&'a [u8]),
    D(i64),
    #[allow(dead_code)]
    X(u64),
}

/// Writes one message with a single system call.
pub fn write(args: &[Arg]) {
    let mut line = [0u8; 512];
    let mut len = 0;
    let mut put = |bytes: &[u8]| {
        let count = bytes.len().min(line.len() - len);
        line[len..len + count].copy_from_slice(&bytes[..count]);
        len += count;
    };
    for arg in args {
        match arg {
            Arg::S(bytes) => put(bytes),
            Arg::D(value) => {
                let mut digits = [0u8; 20];
                let mut at = digits.len();
                let mut rest = value.unsigned_abs();
                loop {
                    at -= 1;
                    digits[at] = b'0' + (rest % 10) as u8;
                    rest /= 10;
                    if rest == 0 {
                        break;
                    }
                }
                if *value < 0 {
                    put(b"-");
                }
                put(&digits[at..]);
            }
            Arg::X(value) => {
                let mut digits = [0u8; 16];
                let mut at = digits.len();
                let mut rest = *value;
                loop {
                    at -= 1;
                    digits[at] = b"0123456789abcdef"[(rest & 15) as usize];
                    rest >>= 4;
                    if rest == 0 {
                        break;
                    }
                }
                put(b"0x");
                put(&digits[at..]);
            }
        }
    }
    let _ = sys::write_all(2, &line[..len]);
}

/// Reports an unrecoverable condition and ends the process.
pub fn fatal(args: &[Arg]) -> ! {
    write(&[Arg::S(b"ue2: ")]);
    write(args);
    write(&[Arg::S(b"\n")]);
    sys::exit_group(127)
}

macro_rules! debug {
    ($($arg:expr),* $(,)?) => {
        if $crate::state::debug() {
            $crate::log::write(&[$($arg),*]);
        }
    };
}
pub(crate) use debug;
