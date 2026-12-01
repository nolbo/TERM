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
    // Only the engine's own directory counts, so that a commit elsewhere
    // (such as the one pinning this binary's digest) leaves it unchanged.
    let git = |args: &[&str]| {
        std::process::Command::new("git")
            .args(args)
            .current_dir("../..")
            .output()
            .ok()
            .filter(|output| output.status.success())
            .map(|output| String::from_utf8_lossy(&output.stdout).trim().to_string())
    };
    let mut source = git(&["log", "-1", "--format=%h", "--abbrev=12", "--", "."]).filter(|commit| !commit.is_empty()).unwrap_or_else(|| "unknown".to_string());
    if git(&["status", "--porcelain", "--", "."]).is_some_and(|changes| !changes.is_empty()) {
        source.push_str("-dirty");
    }
    println!("cargo:rustc-env=UE2_SOURCE={source}");
    println!("cargo:rerun-if-changed=build.rs");
    // Recomputed when the engine's files change or a commit is made.
    println!("cargo:rerun-if-changed=..");
    println!("cargo:rerun-if-changed=../../Cargo.toml");
    if let Some(index) = git(&["rev-parse", "--path-format=absolute", "--git-path", "index"]) {
        println!("cargo:rerun-if-changed={index}");
    }
}
