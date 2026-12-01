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
    // The source the engine was built from, for diagnostics.
    let source = std::process::Command::new("git")
        .args(["describe", "--always", "--dirty", "--abbrev=12"])
        .output()
        .ok()
        .filter(|output| output.status.success())
        .map(|output| String::from_utf8_lossy(&output.stdout).trim().to_string())
        .unwrap_or_else(|| "unknown".to_string());
    println!("cargo:rustc-env=UE2_SOURCE={source}");
    println!("cargo:rerun-if-changed=build.rs");
    println!("cargo:rerun-if-changed=../../../../.git/HEAD");
}
