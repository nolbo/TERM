//! Link settings of the engine executable.
//!
//! The engine is a static, position-independent executable without a C
//! runtime: the kernel loads it directly, and it relocates itself.

fn main() {
    for arg in [
        "-nostartfiles",
        "-nostdlib",
        "-static-pie",
        "-Wl,--no-dynamic-linker",
        "-Wl,-z,text",
        "-Wl,-z,norelro",
        "-Wl,-z,max-page-size=65536",
        "-Wl,--build-id=sha1",
        "-Wl,-e,_start",
    ] {
        println!("cargo:rustc-link-arg-bin=ue2={arg}");
    }
    println!("cargo:rerun-if-changed=build.rs");
}
