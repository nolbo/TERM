//! Access to memory named by guest pointers.
//!
//! Every read or write of guest memory goes through this module, so that
//! fault recovery can be added in one place. For now a null pointer yields
//! `EFAULT` and any other bad pointer faults in the engine, which ends the
//! process the same way the bad access would have in the guest.

use ue2_core::errno::{EFAULT, ENAMETOOLONG};
use ue2_core::path::PATH_MAX;

/// Copies a NUL-terminated string and returns its length.
pub unsafe fn read_cstr(ptr: usize, out: &mut [u8; PATH_MAX]) -> Result<usize, i32> {
    if ptr == 0 {
        return Err(EFAULT);
    }
    let src = ptr as *const u8;
    for (index, slot) in out.iter_mut().enumerate() {
        let byte = src.add(index).read();
        *slot = byte;
        if byte == 0 {
            return Ok(index);
        }
    }
    Err(ENAMETOOLONG)
}

pub unsafe fn read<T: Copy>(ptr: usize) -> Result<T, i32> {
    if ptr == 0 {
        return Err(EFAULT);
    }
    Ok((ptr as *const T).read_unaligned())
}

pub unsafe fn write<T: Copy>(ptr: usize, value: T) -> Result<(), i32> {
    if ptr == 0 {
        return Err(EFAULT);
    }
    (ptr as *mut T).write_unaligned(value);
    Ok(())
}

pub unsafe fn write_bytes(ptr: usize, bytes: &[u8]) -> Result<(), i32> {
    if ptr == 0 {
        return Err(EFAULT);
    }
    core::ptr::copy_nonoverlapping(bytes.as_ptr(), ptr as *mut u8, bytes.len());
    Ok(())
}

pub unsafe fn read_bytes(ptr: usize, out: &mut [u8]) -> Result<(), i32> {
    if ptr == 0 {
        return Err(EFAULT);
    }
    core::ptr::copy_nonoverlapping(ptr as *const u8, out.as_mut_ptr(), out.len());
    Ok(())
}
