//! Access to memory named by guest pointers.
//!
//! Every read or write of guest memory goes through this module. The copies
//! run in routines whose faults the signal handler turns into `EFAULT`, so
//! a bad pointer fails the system call as it would in the kernel.

use crate::arch::{ue2_copy_user, ue2_strncpy_user};
use ue2_core::errno::{EFAULT, ENAMETOOLONG};
use ue2_core::path::PATH_MAX;

fn done(result: isize) -> Result<(), i32> {
    if result == 0 {
        Ok(())
    } else {
        Err(EFAULT)
    }
}

/// Copies a NUL-terminated string and returns its length.
pub unsafe fn read_cstr(ptr: usize, out: &mut [u8; PATH_MAX]) -> Result<usize, i32> {
    if ptr == 0 {
        return Err(EFAULT);
    }
    match ue2_strncpy_user(out.as_mut_ptr(), ptr as *const u8, PATH_MAX) {
        len if len < 0 => Err(EFAULT),
        len if len as usize >= PATH_MAX => Err(ENAMETOOLONG),
        len => Ok(len as usize),
    }
}

pub unsafe fn read<T: Copy>(ptr: usize) -> Result<T, i32> {
    if ptr == 0 {
        return Err(EFAULT);
    }
    let mut value = core::mem::MaybeUninit::<T>::uninit();
    done(ue2_copy_user(value.as_mut_ptr() as *mut u8, ptr as *const u8, core::mem::size_of::<T>()))?;
    Ok(value.assume_init())
}

pub unsafe fn write<T: Copy>(ptr: usize, value: T) -> Result<(), i32> {
    if ptr == 0 {
        return Err(EFAULT);
    }
    done(ue2_copy_user(ptr as *mut u8, &value as *const T as *const u8, core::mem::size_of::<T>()))
}

pub unsafe fn write_bytes(ptr: usize, bytes: &[u8]) -> Result<(), i32> {
    if ptr == 0 {
        return Err(EFAULT);
    }
    done(ue2_copy_user(ptr as *mut u8, bytes.as_ptr(), bytes.len()))
}

pub unsafe fn read_bytes(ptr: usize, out: &mut [u8]) -> Result<(), i32> {
    if ptr == 0 {
        return Err(EFAULT);
    }
    done(ue2_copy_user(out.as_mut_ptr(), ptr as *const u8, out.len()))
}
