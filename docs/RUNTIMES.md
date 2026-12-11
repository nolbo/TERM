# Runtimes

The [Direct Linux experiment](DIRECT_LINUX_EXPERIMENT.md) was retired on 2026-09-30 in favor of improvements to the existing Rootless runtime. Its source, partial results and unresolved compatibility audit are preserved as historical records; its executables and instrumentation are no longer active. Android Native/Bionic, Userspace Linux and AVF remain the product runtimes.

## Runtime matrix

| Runtime | Availability | Userspace | Kernel | Package system |
| --- | --- | --- | --- | --- |
| Android Native | stock APK, immediate | Android/Bionic | Android | native recipe/cache (bounded set) |
| Userspace Linux | stock ARM64 APK, automatic on-demand bootstrap | Debian, Ubuntu or Arch Linux ARM through PRoot or the Userspace engine v2 (`ue2`), recorded per Environment: ue2 by default on 4 KiB-page devices, otherwise PRoot with ue2 through Labs | Android | distribution `apt`/`dpkg` or `pacman` |
| AVF Debian | privileged product build only | Debian/glibc | guest Linux kernel | official `apt`/`dpkg` |

The zero-special-permission product is Native plus Rootless Debian. AVF is an
optional enhanced runtime and is never an automatic fallback.

Native and Rootless session RSS measurements capture the root PID and start ticks
before starting the process reaper. In non-debuggable builds, a forked child can
be hidden by `/proc` access policy until it executes its shell or PRoot binary;
identity capture retries for up to about one second during session creation.
The runtime does not enable debugging or change process dumpability. Permanent
access restrictions, exited sessions and AVF remain unavailable; RSS still
counts shared pages per process and can omit detached daemons.

## Native

Native PTYs are owned by `VmRuntimeService` in `:vmhost`. The current bootstrap
is `/system/bin/sh` with app-private home and temporary directories. Dynamic
executables from writable app data are not supported at target SDK 35.

Live sessions retain the started foreground service and a notification showing
their count. With zero live sessions and no pending setup/create operation, the
notification and foreground status are removed and the service releases its
started lifetime and wake lock. A bound UI can still create another session;
once it unbinds, Android can destroy the idle service. Setup/create operations
are protected only until completion or failure. The service is not sticky and
does not claim to restore PTYs after process death. Android 13+ notification
permission is requested by the UI; denial does not prevent session execution.
The notification offers an explicit terminate-all action routed directly to the
service through an immutable PendingIntent. It terminates the current sessions
across registered runtimes, refreshes the authoritative list, and retains any
session whose termination failed. The batch also works without a bound UI.

Terminal classes use `dev.terminal.emulator` and the renderer uses
`dev.terminal.view`. These internal names do not change the app ID, stored
environment paths, or existing `termux-*` guest compatibility commands.

`libterminal-jni.so` is rebuilt from `terminal-emulator/src/main/jni/terminal-jni.c` for every supported
ABI and uses 16 KiB ELF segment alignment. On ARM64 Linux build hosts, where
Google's NDK host executables are unavailable, the build uses the native Clang
driver with the official NDK r28 sysroot and compiler runtime archives.

## Userspace Linux

The [independent engine design](USERSPACE_ENGINE_DESIGN.md) plans a ptrace-free
replacement for the execution engine. It reviews proroot's public descriptions
and proot-rs source while defining independent implementation contracts. The
production replacement is not complete or selected by current APKs. Initial
independent probes and their limitations are tracked in
[implementation status](USERSPACE_ENGINE_IMPLEMENTATION.md); the behavior below
describes the existing PRoot runtime.

Userspace Linux installation can be explicitly cancelled from its environment detail or installation dialog. The owning service stops only that backend's preparation, cleans temporary downloads/extraction, and retains any activated rootfs, home and workspace. A retry recovers interrupted package operations before verifying readiness. Closing a view does not cancel installation.

Each approved distribution uses its own `RootlessDebianBackend` instance (the
existing class name is retained). Debian retains its independent rootfs at
`files/rootless/debian/rootfs`, including `/bin/sh` and `apt`, before creating a
session. Selecting an uninstalled Environment first asks whether to install;
only approval permits `RootlessBootstrapper` to download the
pinned ARM64 archive over HTTPS, verify its SHA-256, safely extract it
into a staging directory while preserving executable modes, and atomically
activate it. Service-owned environment preparation then installs the official
distribution defaults, restores missing startup/locale settings, and verifies
packages and executable commands before readiness. Existing usable images are
completed in place, with package failures retried without rootfs replacement.
Stale downloads and staging trees are removed before a serialized
retry. Interrupted or corrupt
app-owned installs are replaced on the next explicitly approved installation; no file
picker, ADB, root, or app-data reset is required. `RootlessSessionController`
starts an APK-packaged, allow-listed PRoot and loader, binds only `/dev`,
`/proc`, `/sys`, the rootless home by default, plus explicitly connected shared directories at `/mnt/term-shares/<name>` for each new session, and owns the
resulting PTY across UI detach.

Channel CI builds now package the pinned accelerated engine (including local rename)
and combined faststat/stdio DSO from the pinned runtime input release. The emulated-link fix selects
`rootless-runtime-20260920-emulated.3`. They enable both
Rootless acceleration and regular-file stdio buffering and fail if either build
setting is missing. Release APK contents are checked against the same hashes.
The 2026-09-30 workload improvements are a separately verified local build input, selected with `rootlessWorkloadPayload=true` together with acceleration and stdio buffering. They fix worker exec ownership, temporary FD inheritance, stat identity, failed hardlink mutations and ARM64 syscall restarts after signals, and add a bounded FD-only timestamp path for static and dynamic binaries. Existing rootfs storage and package databases need no conversion. [ROOTLESS_AGENT_PERFORMANCE.md](ROOTLESS_AGENT_PERFORMANCE.md) records the source/preparation workflow and validation: correctness passed, but package wall-time gains were not established and large-repository work regressed. The candidate is not adopted as the default payload and has not been published as a new channel runtime.

The installed app never downloads this runtime. Manual builds still need explicit
Gradle properties; see `tools/rootless/prepare-release-runtime.py` and the channel
workflow. Acceleration also supports emulated hardlinks; storage conversion is not required. The older general dev APK from `951bc7b1bf71` did not enable this profile.

New installations probe hardlinks in unpublished staging and record either
`native-hardlinks-1` or `emulated-hardlinks-1`. Ordinary Android SELinux policy
forbids untrusted apps from creating real hardlinks, so emulation is the expected
stock-device format. (ue2 Environments record `native-hardlinks-1` or ue2's own
`ue2-link-store-1` instead; see the ue2 Storage notes below.) Both formats, including unmarked legacy installations,
receive the packaged acceleration profile. Emulated installations retain
`--link2symlink`; ordinary metadata/open/create/close operations use validated
fast paths, while virtual link-count mutations keep PRoot bookkeeping.
No data conversion or marker rewriting is necessary to accelerate an existing
installation. Unknown, corrupt or symlink markers remain rejected.

The old migration IPC is retained only to recover interrupted conversions.
Settings exposes it only when a journal exists for the selected distribution;
recovery still excludes all sessions and workspace writers. It does not start
another native-link conversion. See [storage recovery](ROOTLESS_MIGRATION.md)
and [emulated acceleration and validation](ROOTLESS_EMULATED_ACCELERATION.md).

Ubuntu 24.04 LTS and Arch Linux ARM have separate `files/rootless/ubuntu` and
`files/rootless/archlinux` roots, homes, temporary files and download caches.
Debian/Ubuntu validate apt; Arch validates pacman. No workspace data directory is shared by default; shared directories require explicit Environment connections. The new-session menu explicitly selects each distribution; Environment settings
show each instance's installation and runtime state; Userspace Linux settings contain only global DNS policy, engine status and runtime information, with limitations shown as a small note below the settings. Existing Debian storage
and `ROOTLESS` session identities are preserved. See
[ROOTLESS_DISTRIBUTIONS.md](ROOTLESS_DISTRIBUTIONS.md) for the pinned catalog and
validation policy.

Userspace Linux DNS defaults to **Use Android network settings**. The engine reads `ConnectivityManager` active-network DNS servers at each new session or installation/repair invocation and binds a generated resolver file over `/etc/resolv.conf`. Custom policy accepts one to three numeric IPv4/IPv6 addresses and applies to every Debian, Ubuntu and Arch Environment, including existing owners creating new sessions. Saving uses service-owned preferences through Binder; Environment rootfs and home are preserved. There is no hardcoded public-DNS fallback when Android supplies no servers. Running applications may cache resolver settings; start a new session to apply a policy reliably. Reading the server list does not route glibc requests through Android Private DNS encryption or reproduce all Android resolver behavior. Network changes are read on the next launch, not watched by a new background worker.

Runtime information reports only the installed engine: actual `proot --version` output when available, allow-listed/executable loader readiness, APK-selected acceleration and faststat, supported ARM64 ABI, and automatic per-Environment link selection. Missing information is shown as unknown, not an inferred version or enabled state. None of these engine internals is user-configurable.

The current PRoot payload and automatic distribution catalog target ARM64. Other
ABIs fail clearly instead of silently redirecting a command to AVF.
The payload is built from pinned Termux PRoot 5.1.107.92 source with pinned
talloc and libandroid-shmem artifacts, and both executable ELFs use 16 KiB LOAD
segment alignment. See `tools/rootless/README.md` for provenance and rebuilding.

PRoot does not provide real root, namespaces, cgroups, kernel mounts, or a full
systemd boot. Syscall and filesystem translation also add overhead.
The packaged PRoot avoids a redundant failed hard-link lookup for ordinary
stat-family paths while retaining fresh metadata checks and link emulation.
See [ROOTLESS_PERFORMANCE.md](ROOTLESS_PERFORMANCE.md) for measurements,
diagnostic controls and validation limits.

[ROOTLESS_FILESYSTEM_REDESIGN.md](ROOTLESS_FILESYSTEM_REDESIGN.md) proposes
in-process filesystem translation with PRoot compatibility handling. This
redesign includes an optional accelerated APK profile. Build with
`-ProotlessAcceleratedPayload=/absolute/path/to/payload` to package the pinned
candidate `proot`, `proot-loader`, and `libproot-faststat.so`. Gradle verifies all
three hashes and ARM64/16 KiB ELF constraints. This APK automatically applies the
validated shared-path/stat/open/create/unlink and ID/TCGETS settings to ordinary
Rootless PTY sessions. The candidate also accelerates regular-file close while
the tracee's descriptor table is isolated after exec. Fork/thread creation and
tracked auxv/netlink descriptors revoke that eligibility until another exec.
Pipes and other descriptors retain the original close path.
The candidate translates ARM64 `fchmodat2`, including no-follow paths and
empty-path operations against the guest working directory. This is required
for current glibc/GNU tar directory permission restoration during extraction.
The glibc preload is bound into the guest only; host PRoot
execution still uses the centralized APK executable loader. Existing guest
preloads follow the acceleration DSO. Guest-supplied PROOT options cannot replace
the APK-selected profile.

An additional experimental build option, `-ProotlessStdioBuffer=true`, requires
that accelerated payload directory to contain the separately pinned combined
faststat/stdio DSO. It enables bounded 64 KiB buffering for eligible glibc file
streams in both native-link and emulated-link sessions and maintenance commands. It is off by default;
raw read/write and fsync are unchanged. Fresh Ubuntu and Debian installation,
maintenance and PTY buffering checks passed on API35 ARM64 redroid. This option
has not established overall 2x I/O performance or physical-device compatibility. Build instructions,
tests and visibility/memory limitations are in
[the stdio experiment](../tools/rootless/io/STDIO.md).

The candidate's package installation, environment configuration and verification
stages use the same profile automatically. Maintenance retains its finite
`--kill-on-exit` process ownership; interactive session ownership is unchanged.

The accelerated Debian installation also installs the official `nscd` package.
The session controller owns one foreground passwd/group cache, starts it before
the first session, and retries after a daemon exit when another session is
created. Cache data and its socket use dedicated app-cache directories; account
files retain the distribution's normal directory layout and inotify watches.
The cache is shared but nonpersistent, with positive/negative TTLs of 2/1 seconds.
Only the daemon uses the owner-pipe and EXITKILL options. Closing its controller
closes that pipe and waits for termination; UI detach leaves the cache running.
Missing packages or failed startup retain direct NSS lookups. Existing verified
installations without nscd do not gain this optimization until environment setup
installs it. Other distributions and the default APK profile do not enable it.
Explicit experimental DSO/notification setup paths remain separate from the
packaged profile to avoid duplicate library bindings or conflicting modes.

The emulated-link acceleration revision removes the native-marker gate and
replaces internal `openat2` probes/walks with Android-allowed `openat` operations.
Published host bindings are opened afresh; every guest suffix component is
resolved through pinned directory FDs without following symlinks. There is no
cross-call path/inode cache. Unsupported cases retain the normal resolver.
The old phase-one numbers are not stock-device measurements. Current comparison
results and remaining device restrictions are in
[emulated acceleration](ROOTLESS_EMULATED_ACCELERATION.md).

### Userspace engine v2

The [Userspace engine v2](USERSPACE_ENGINE_V2_DESIGN.md) (`ue2`) is a separately
implemented in-process engine without ptrace. Its measurements and known gaps are in
[implementation status](USERSPACE_ENGINE_V2_IMPLEMENTATION.md). It is wired in as an
alternative engine of the same Rootless backend, chosen per Environment when the
Environment is created. Which engine a new Environment gets by default depends on the
device's page size (`RootlessEnginePolicy`): ue2 on 4 KiB-page devices, where it has been
checked on a real phone, and PRoot on every other page size (16 KiB, ...), where ue2 is
still offered only through Labs. The rest of this document describes PRoot unless it
names ue2.

- **Build.** Every build packages the reviewed payload committed in
  `android-runtime/src/main/rootless/ue2` (`ue2` and its `ue2-runtime.json`, written by
  `tools/rootless/prepare-engine-v2.py --output DIR`). `-ProotlessEngineV2Payload=/absolute/dir`
  substitutes another directory containing `ue2`. Gradle stages it as
  `lib/arm64-v8a/libue2.so` (unstripped by AGP) and always checks its SHA-256 against the
  committed pin `android-runtime/rootless-engine-v2.sha256`. It also requires an ARM64
  little-endian position-independent ELF without `PT_INTERP` whose LOAD segments are
  aligned to at least 16 KiB. `ROOTLESS_ENGINE_V2_SHA256` describes the result; every build packages ue2, so there
  is no inclusion flag. There is no build-time default
  engine: packaging ue2 never changes which engine a new Environment records. To replace
  the payload, run `python3 tools/rootless/prepare-engine-v2.py --output
  android-runtime/src/main/rootless/ue2` and write the new `sha256` from its
  `ue2-runtime.json` to the pin file.
- **Selection.** The engine is stored in `runtimeMetadata.engine` (`"ue2"`; absent
  means PRoot) when the Environment is created and never changes. The default engine is
  `RootlessEnginePolicy.defaultEngine(pageSize, ue2Included)`: ue2 exactly when the
  kernel page size (`sysconf(_SC_PAGESIZE)`) is 4096 and the build includes ue2, PRoot
  otherwise (including when the page size cannot be read).
  - *4 KiB-page devices.* In the profile editor, **Userspace Linux** creates a ue2
    Environment and **Userspace Linux (PRoot)**, always listed right after it, creates a
    PRoot Environment. The Labs switch is hidden, and so is the Labs category, which has no
    other row. On a fresh install the built-in Debian, Ubuntu and Arch profiles get new ue2
    Environments (`env-Debian`/`env-Ubuntu`/`env-Arch`) on independent storage instead of
    legacy PRoot storage (below).
  - *Other page sizes.* **Userspace Linux** creates a PRoot Environment. **Settings → Labs
    → Use the ue2 engine** (off by default) adds **Userspace Linux (ue2)** after it, with
    the same distributions, shell defaults and permissions, recording `engine = "ue2"`.
    Turning Labs off hides the choice again but changes no Environment, and an unsaved
    draft that already chose it keeps it until the user changes it.

  Runtime names come from one mapping (`RuntimeLabels.kt`): Environments on the device's
  default engine are **Userspace Linux**, the other engine is marked: **Userspace Linux
  (PRoot)** on 4 KiB-page devices, **Userspace Linux (ue2)** elsewhere. Existing
  Environments never change engine: migrated, legacy and restored storages, default
  Environments created by an earlier install and Environments chosen with "Use an
  existing environment" stay on their engine. Unknown values fail closed. A ue2
  Environment in a build without ue2 reports that setup is required and is not
  installable. It is never opened with PRoot.
- **Built-in defaults on a fresh install.** The built-in Userspace Linux profiles normally
  use the legacy per-distribution storage served by the per-distribution PRoot backends,
  which cannot run ue2. `EnvironmentRegistry` decides once, in the first manifest
  transaction that carries those built-in profiles, and records the decision
  (`builtInRootlessEnvironmentsDecided`). Only if the manifest then has no Environment,
  profile, storage (including legacy directories on disk), tombstone, legacy adoption or
  pending restore at all, and the device defaults to ue2, it creates one ue2 Environment
  per built-in profile on UUID storage (internal-storage access on, as for the legacy
  defaults) and stores only the connection (`builtInEnvironments`: profile id →
  runtime, Environment and storage id). The built-in profiles themselves stay unsaved and
  dynamic. Every other install, including every existing one, keeps legacy PRoot storage;
  if a connected Environment record disappears the built-in falls back to legacy storage.
- **Launch.** Interactive sessions run
  `libue2.so --rootfs R --bind …|--share … --cwd DIR --supervise -- /usr/bin/env -i …`,
  using the same bindings in the same order and the same guest environment as PRoot.
  Shared folders and `/sdcard` are passed with `--share`, so ue2 keeps host semantics
  there. Maintenance commands use `--kill-on-exit` instead. ue2 gets no PRoot
  acceleration, NSS cache, `nscd` package or `PROOT_*` variables, and its host
  environment is only `HOME` and `TMPDIR`. Paths are normalized (repeated and trailing
  `/` removed) and must then be absolute without `.` or `..` segments; guest paths may
  not contain `:`; at most 32 binds and shared folders are allowed in total. Each
  remaining violation is refused with an error, never truncated.
- **Lifetime.** Under `--supervise` the session's root process is ue2's supervisor,
  which waits for every descendant as PRoot does. Closing a session sends SIGHUP and
  SIGTERM, which the supervisor forwards to its children (it takes signals
  synchronously, so signals sent back to back are all forwarded), waits up to 2 s, then
  kills every remaining descendant of the supervisor (it is a subreaper, so `nohup`
  daemons are among them) and the supervisor itself, as PRoot's exit-kill ends every
  tracee. A supervised session starts with every signal at its default action and none
  blocked, although the app process ignores SIGHUP; background jobs therefore hang up
  as in a terminal on Linux.
- **Storage.** ue2 opens two rootfs storage formats and refuses the rest at launch:
  - `native-hardlinks-1`, chosen when the storage keeps real hard links (probed before
    the download). It launches without a link store, as before.
  - `ue2-link-store-1`, chosen when the storage refuses hard links, which is the
    ordinary unrooted phone (see above). No root is needed: ue2 emulates every
    `link(2)` the host refuses with its own link store
    ([decision I17](USERSPACE_ENGINE_V2_IMPLEMENTATION.md)). The store is
    `<environment root>/ue2-links` (mode 0700, a sibling of `rootfs`, outside every
    bind). It is created before the installation's first engine command, and every ue2
    launch of the Environment (setup stages and sessions) passes
    `--link-store <store>`. Each guest name of a multiply linked file is a stub, a
    regular file of mode `01000` whose size and mtime name the object and slot; the
    data is `<store>/<object in hex>/data`. Only files the Environment owns alone are
    emulated: a link whose new name is in a shared folder or `/sdcard` (`--share`), or
    whose existing name is in one of them, is a single bound file (such as
    `/etc/resolv.conf` or the app's USB client) or lies outside the rootfs and the
    Environment's directory binds, gets the host's answer unchanged (normally `EACCES`),
    so ue2 never moves a file others use into this store. The rootfs archive's own tar hard links are not made by the app
    in this format: the extractor validates and orders them, then one engine command
    in the unpublished staging rootfs (`ue2 --rootfs <staging> --link-store <store>
    --kill-on-exit -- /bin/sh -c '… ln -- target link …'`, reading guest path pairs
    from `/.terminal-hardlinks`, which is removed afterwards) creates them before
    directory modes are restored. A failure fails the installation.

  `EMULATED` and `LEGACY_EMULATED` (PRoot formats) are refused for ue2, and PRoot
  refuses `ue2-link-store-1`. App versions that predate the value reject it as an
  unknown marker, so a downgrade fails closed instead of opening stubs with PRoot.
  App code that reads rootfs files from the host (rootfs and environment validation,
  locale and home seeding, terminal graphics file transfer, storage size) recognises a
  stub and reads its data in the store; it never creates or changes stubs. A restored
  data pin wins: `native-hardlinks-1` still requires real hard links, and a pin ue2
  cannot open is refused before the download. The native-link migration refuses the
  link-store format. Removing the rootfs removes the store with it. When home is kept
  (removal keeping home, or a reinstall of a damaged rootfs, which deletes the store),
  every stub in home is first turned back into an ordinary file holding its data
  (written beside the stub and renamed over it); names that shared an object become
  independent copies. Programs such as git create such names in home, since they save
  files with link(2). This is refused before anything is deleted only if a stub's data
  is missing. Besides home, the only private bind where stubs can appear is
  `<environment root>/tmp/graphics-shm` (`/dev/shm`); it is scratch space and is
  deleted together with the store. The store is deleted last (after home and that
  directory), so an interrupted removal leaves the store as the sign that stubs may
  remain. Because ue2 numbers objects by host inode numbers, which the file system
  reuses, a new link-store installation is refused before the download while home
  still holds stubs from an earlier store, and stale `/dev/shm` scratch space is
  cleared first. Guest ownership and mode are kept in `user.ue2.m` extended attributes. A
  `native-hardlinks-1` ue2 Environment has no separate marker, so an older app that
  ignores `engine` would open it with PRoot, without the recorded ownership; if that
  app rewrites the registry, the field is lost.
- **Test-only link emulation switch.** Emulators usually allow hard links, so the
  link store would not be exercised there. In a **debug build only**, when the Android
  system property `debug.term.ue2.emulate_links` is `1` while a new ue2 Environment
  is installed (`adb shell setprop debug.term.ue2.emulate_links 1`), the app installs
  it as `ue2-link-store-1` even where hard links work, records that choice in the
  store (`ue2-links/.emulate-links`), and adds `--emulate-links` to every launch of
  that Environment. Release builds never read the property and ignore the record.
  Setting the property does not change an existing Environment.
- **Backup.** Data and Full backups of ue2 Environments record the guest view
  (ownership, mode, device numbers, link stubs resolved to their data, hard-link groups)
  in manifest version 2, which older app versions reject. A restore always creates a new
  ue2 Environment (never PRoot, regardless of the Labs switch), picks native hard links or
  a new link store like a fresh installation, and applies ownership, modes, devices and
  hard links with one engine command. A Data backup is refused when home needs any of
  them. See [BACKUP_RESTORE.md](BACKUP_RESTORE.md#userspace-engine-v2-ue2-environments).
- **Diagnostics.** The Userspace Linux diagnostics show whether the build includes ue2,
  whether `libue2.so` is executable, and its pinned SHA-256. The engine is never run to
  produce them.

## AVF Linux

The image progress card can cancel its current WorkManager attempt, including queued work or retries. Cancellation interrupts download, verification and copying before atomic activation and removes that attempt's temporary files. An already activated image is preserved; no VM or terminal session is terminated. Installation can be requested again in the same environment.

The installation job asks for a `dataSync` foreground service at start and at each step. Android 12+ refuses that service when a retry, a rescheduled run after lost network or a job timeout, or a run delayed by its network constraint starts while the app is in the background, and Android 15+ also refuses it after the daily `dataSync` limit. A refusal is recorded as `image.background` in AVF diagnostics; the job continues as an ordinary WorkManager job instead of failing, and the system may stop and reschedule it more often. A system stop keeps that work's verified artifacts and partial-download cache so the rescheduled run resumes; only cancellation, failure or completion removes them. Up to three network failures per installation are retried; system stops and reschedules do not count toward that limit.

Every failed AVF image job and every failed Userspace Linux preparation stores an installation error report in **Diagnostics & Reports → Reports → Error reports**, and the failure's **View error report** action opens it directly (a dialog without a stored report ID opens the report list). The report records the untranslated cause and full exception chain, where the attempt stopped (phase, artifact, bytes, elapsed time, work run and network retries, whether the foreground service ran), the release/distribution and engine, and the app, device, storage, network and power state. AVF initialization failures include the runtime service's stack trace, and an initialization timeout is reported as a failure rather than a silent cancellation. See [SECURITY.md](SECURITY.md#installation-failure-report-boundary) for what is and is not recorded.

When the platform stops a new AVF boot, the user-facing failure names the platform stop reason, and the AVF diagnostic log records the host CPU and memory state at `vm.run`. A networked boot the platform stops within 3 seconds is reported as a platform VM-networking failure with the option to turn off guest networking; on the One UI 9.5 beta the platform's crosvm rejects `--net`. See [AVF_NOTES.md](AVF_NOTES.md#early-platform-stop-after-run).

Debian, Ubuntu 24.04 LTS and Arch Linux ARM use the same AVF install, initialization retry, start/stop and image-removal flow. Distribution is fixed when creating an Environment and verified at the image/VM boundary. Signed catalog availability is independent per distribution; the current committed default pin remains Debian until Ubuntu/Arch production and publication are verified. See [AVF_DISTRIBUTIONS.md](AVF_DISTRIBUTIONS.md).

The APK includes the AOSP AVF execution driver. AVF still needs a supported Android 15+ device, both system permissions, and a compatible device-provided custom-image API authorized by the platform. The API declarations are compile-only. Each Profile starts or reuses its own Environment; service binding does not start a runtime. AVF uses a separate image/root filesystem and guest session daemon. See `AVF_NOTES.md`.

Saving an AVF profile with a new Environment opens that environment's image installation choice. Online installation is an explicitly approved background job that verifies the image, boots its VM through the runtime service and refreshes package indexes once with the selected distribution’s package manager. It creates no terminal session and stops only a VM started solely for initialization; a following launch reuses its owner. Failed/offline initialization retains installed disks and exposes a retry. With guest networking turned off, the refresh cannot succeed, so installation completes without it and says so, session starts are not blocked, and the refresh stays pending until the first start with guest networking. A refresh that fails because the guest cannot resolve or reach its mirrors reports a network error instead of a generic failure. Existing installs without an initialization request are unchanged. Environment details display image status and progress shared by all its profiles. A session may wait for an approved job, but a missing image without one requires installation through environment settings; opening a session never implicitly downloads an image. AVF environments retain a VM identity plus persistent system/home/config images; global AVF settings control engine policy only.

## Rootless USB

New Rootless sessions expose optional `terminal-usb` (Python 3 required).
Android brokers approved raw interfaces, serial drivers and explicit alternate
settings. PyUSB uses an explicit backend; serial PTYs provide byte compatibility.
An apt-installed ADB server can use the private USB relay; standard MTP/PTP and
host-picked Android-mounted removable folders provide bounded file access. PRoot
does not gain kernel USB drivers or FUSE mounts. ARM64 Android also hosts a
private usbmuxd/libimobiledevice worker for separately approved iPhone pairing,
limited information queries and unpairing. It does not expose unchanged Linux
`idevice*` tools. None of these paths imply all-device compatibility. See [USB.md](USB.md) for limits.

## Shared state

Logical Workspaces group sessions without owning files. Independent shared directories provide Native/Rootless access only; AVF has no host shared-directory or `/sdcard` mount support. Native uses Android primary storage under the actual all-files grant. New Rootless sessions bind it at `/sdcard` only when the saved Environment choice and actual OS grant allow it. Existing local sessions keep mounts until exit. Android may terminate app processes on permission revocation. Other apps’ protected data stays inaccessible; root filesystems and package databases remain separate.

The Environment **Permissions → Internal storage access** choice controls Rootless connections. Native shows the actual common OS permission; AVF has no storage permission controls. Legacy AVF sharing metadata and files remain preserved, but a running VM with a sharing lease requires explicit stop/start before reconnect. Stopped VM configurations are refreshed without exports and without replacing disks. New guest images omit mount/broker prerequisites while preserving terminal transport recovery. See [SHARED_FOLDERS.md](SHARED_FOLDERS.md).

## Inline terminal images

The shared SIXEL/kitty renderer supports animation, Unicode placeholders,
relative placements and cropping without additional permissions. Native and
Rootless PTY owners resolve local files before recording output; Rootless also
binds a distribution-private `/dev/shm` for shared-memory transfers. AVF resolves
files/shared memory inside the guest daemon. Native POSIX shared memory remains
unsupported. Native/Rootless legacy replay retains up to 8 MiB at safe sequence
boundaries. UI restoration uses complete runtime-owned terminal checkpoints,
including retained history and graphics, independently of this raw replay limit.
The updated AVF daemon drains every running PTY while its host is connected.
See [TERMINAL_GRAPHICS.md](TERMINAL_GRAPHICS.md) for paths and limits.

## Battery and background work

`ALWAYS_AWAKE` is the default power policy: a live session, explicitly started Environment or host/guest operation retains a renewable, time-bounded partial wake lock even with no UI, output or shell activity signal. No inactivity deadline ends this protection. With no remaining sessions, explicitly started Environments or work, the service releases the lock and its foreground/started lifetime. The old implicit `BATTERY_OPTIMIZED` default migrates once; policies explicitly selected in settings are preserved.

Scheduled renewal extends the non-reference-counted lock's ten-minute timeout in place every nine minutes, without releasing CPU protection between acquisitions. This avoids a suspend opportunity during screen-off AVF transport work. Repeated work/output updates do not postpone renewal; stopping the last work item or destroying the runtime cancels renewal and releases the lock. This host-only correction requires no guest image update.

All runtimes expose power policy under terminal settings, including stock Native/Rootless builds without AVF privileges. The adjacent battery-optimization action asks Android to exempt this app from Doze, displays the actual `PowerManager` grant on return, and falls back to the system exemption list when the direct request is unavailable. The exemption is optional and user-controlled; a foreground service or partial wake lock alone does not remove Doze network restrictions. Manufacturer restrictions, force-stop and actual process death can still terminate work. Keeping sessions awake consumes more battery.

`KEEP_ACTIVE_WORK_RUNNING` follows live OSC 133 command activity, host operations and AVF `WORK_ACTIVE`/`WORK_IDLE`, rather than the mere existence of a running shell. Known idle prompts release the partial wake lock; silent known commands keep it until completion even after UI detaches. Task notification settings are independent. If hooks are unavailable or overwritten, a conservative ten-minute lease from creation or live I/O preserves temporary protection without an indefinite idle wake lock. Silent work in an uninstrumented shell beyond that lease cannot be identified reliably; use working command hooks, AVF work reports or the explicit `ALWAYS_AWAKE` policy for that case. Background shell jobs without a command/guest work signal are subject to the same signal limitation.

UI terminal mirrors remain subscribed for five seconds after the terminal Activity becomes invisible, then detach without stopping PTYs, sessions, the runtime or runtime-side terminal parsing. Return restores both screens, scrollback, parser state, graphics and saved viewport from a fresh authoritative checkpoint. UI redraw notifications are combined once per frame; output bytes are neither dropped nor throttled. Hidden/background terminal views cancel graphics redraw callbacks.

AVF terminal queries, including cursor-position and device-status queries used by TUIs, are answered by the runtime without a UI mirror. Their replies are sent independently of output parsing so a burst of output ahead of a WRITE acknowledgement cannot deadlock the receiver. Reply order and session/connection identity are preserved; terminal replies do not renew shell-activity leases. This host-side fix applies to installed AVF distributions without an image update.

Current AVF guest builds use direct host-only vsock 40500 with no session relay,
replay ACKs, Unix hop or recovery heartbeats. One event loop drains PTYs and
collects child exits even without a client. Slow or absent consumers cannot block
guest output: bounded tails shed old output with an explicit gap notice. The host
discards incomplete terminal/control sequences and checkpoints UI mirrors without
removing sessions. Missing TUI output may require a redraw. Unknown input results
are never retried. At resize, congested old-geometry output is explicitly dropped
before acknowledging the new geometry. Verified Environment stop still removes
its sessions; transient transport loss alone does not. See `PROTOCOL.md` for
bounds and `AVF_UPDATES.md` for the required stopped-Environment guest update.

The current guest also uses pidfd readiness in that same loop to reap a shell
that exits while a background descendant holds its PTY. EOF alone does not send
SIGHUP to a live shell. Final draining is finite; exit/history and pending-input
failure no longer depend on a descendant closing its descriptors. Explicit close
removes the session immediately, with no per-close reaper thread. Input saturation
rejects the WRITE or drops a local graphics reply, never a sibling session.
Reusable poll storage, single request decoding, direct frame encoding and reused
empty live-session queues reduce transient allocations without adding services.
Media conversion yields after at most 21 KiB of source data per session turn, so
sibling output, resource queries and termination run before a whole image finishes.
Each quantum is read together, retaining ordinary 3 KiB Kitty encoding chunks.
Failed reads cancel the partial Kitty upload without replacing committed images.
Resize also clears already-read raw remainder and cancels incomplete conversion
before acknowledging geometry; the source is retained on cancellation and the
guest receives an ECANCELED reply subject to its quiet setting and input capacity. Host gap
handling cancels incomplete multipart transfers on both screens while retaining
existing images/history. Slow regular-file operations remain synchronous; actual
AVF latency needs device measurement after a verified guest update.

Host terminal delivery has a lazy 9 MiB / 512-event queue and one delivery
coroutine on the existing dispatcher, replacing the former SharedFlow buffer.
A slow consumer cannot stop RPC reception. Overflow sheds output with gap notices,
while resize/exit markers retain their per-session ordering. One maximum supported
image fits; unlimited output does not. Metadata-only overload reconnects rather
than losing ordering markers. No extra service, socket or thread is introduced.

Session-exit list refresh and workspace/migration reconciliation also run outside the output collector, with one worker and one coalesced pending pass. A sibling's output cannot block the list response behind a waiting exit handler. Updated guests additionally release a naturally exited session's PTY after its final output and exit status, retain its history until explicit close, and poll only running sessions. For legacy installed images, permanent replay-owner closure wakes both internal socket pumps, including blocked writes. These two guest fixes require an updated verified guest component/image and a stopped-Environment update under `AVF_UPDATES.md`; updating the APK alone applies only the host reconciliation fix.

The guest graphics adapter passes UTF-8 text and complete ANSI CSI sequences through with one output copy when no string command is pending, carrying UTF-8 continuations across chunk boundaries. Malformed text, raw C1 controls, partial escapes and OSC/DCS/APC strings retain the full parser, including guest-file/shared-memory image conversion. This optimization needs an updated verified guest component/image; it does not disable terminal images or change the wire format. Host work tracking reuses parsed terminal activity, and terminal locks/checkpoint capture are scoped per session; those host changes apply with an APK update. Deferred checkpoint compression/storage uses a bounded capture budget and retains the original per-session file fallback under pressure. Repeated cell styles use compact row serialization during capture; densely changing styles retain array encoding, with full history and cell metadata preserved.

Slow or frozen UI callback consumers cannot hold up runtime terminal parsing. A bounded observer queue invalidates an overloaded mirror and restores it from a fresh checkpoint, preserving the live PTY. Legacy output listeners also receive an explicit resynchronization error on overload. Host diagnostic metadata is kept in logcat under `TermConnection` and the app-private `connection-events.log` (at most 1,000 records and 256 KiB). Settings → Diagnostics and reports → AVF diagnostic logs controls recording (enabled by default), refreshes, searches, copies and clears saved events without starting a VM. Disabling retains history and prevents disabled-period events from being saved later. Deletion rejects older queued events without changing recording or VM state. Guest journals are not collected by this screen; sharing events exclude paths, tokens and terminal contents. Guest diagnostic additions require an updated image; existing installed disks are not modified by updating the APK. Broker v1 still fails its VM closed. Verified broker v2 images recover transient links and isolate failed shares with mount guards. Legacy installed images declaring `sessionResumeVersion=1` retain one session protocol stream across socket replacement for up to 60 seconds; bounded buffers backpressure PTYs and preserve input/output ordering. Owner/process death does not restore lost emulator state.

Failed guest/session, bridge and port-agent links back off through 2, 4, 8, 15, 30, 60 and 120 seconds, capped at 120 seconds. Success, explicit work and new session creation reset backoff; pending delays respond to explicit work. No live session, explicitly started Environment or pending/guest work means no session reconnect loop. A pending platform stop verification still retries until proved or superseded by a successful owner recovery. Each Environment schedules its own attempts and delay; a slow owner cannot delay another owner’s next attempt. Each AVF Environment owns its Android bridge and work signals independently. Connected event-driven port/task observers remain event-driven.

Input resets retry delays but schedules session recovery only for a disconnected AVF owner with work demand. Healthy typing does not start a reconnect worker, query every owner's session list or collect temporary Workspaces. Legacy recovery streams reuse bounded receive/send scratch buffers and flush up to four currently ready frames together; pending ACKs and short interactive packets do not wait for a full batch. There is no batching timer or change to replay credit, ordering or reconnect authority. Host changes apply with the APK; guest relay changes require an updated verified component/image. See the measured scope and limitations in [AVF_NOTES.md](AVF_NOTES.md#interactive-transport-regression-review).

Both legacy and resumable frame transports decode directly into one independently owned payload array using common header validation. SFTP writes each complete length-prefixed packet once and flushes immediately. These host optimizations preserve packet limits, byte order, socket-recovery budgets and file-handle lifetime; they require no guest/image update.

Keyboard/paste input is ordered per session within its Environment controller, so an unread PTY does not hold another session's input queue. A shared 256-packet limit and per-session 64-packet limit include active writes; overload is reported immediately. Each packet retains the session/controller identity captured when accepted. Session exit, termination or controller replacement rejects old pending input instead of sending it into a new connection. The existing resumable stream can still recover raw sockets while retaining the same controller. Service shutdown cancels input workers and discards pending packets. No input or uncertain write is automatically retried, and no guest/image update is needed.

Terminal resize/configuration waits are isolated per session. Waiting for a guest response no longer holds the shared emulator lock or the service's entire terminal command queue. Output continues at the old geometry until the ordered resize response boundary, then uses the new geometry; checkpoints and callback ordering stay atomic. Replaced or exited sessions reject late resize completion. CREATE/ATTACH network waits also leave existing terminal state available. These host changes retain the existing connection recovery budgets and need no guest/image update.

A failed socket send disconnects its logical session client instead of leaving it falsely connected. Both transport versions allow ten seconds per request, independently of the sixty-second raw-link recovery window. A completed ordinary request can expire without disconnecting sibling requests; unconfirmed creation or ordered resize requires reconciling the logical client. Cancelling/timing out a transmitted command does not establish whether it executed, and the app never resends it automatically. Blocked native reads/writes are shut down on close. A late platform connection is closed rather than attached after its caller gave up.

Actual VM stop is handled separately: the platform must prove that VM stopped before the service removes its dead session records and reports unrecoverable loss. Other Environment sessions/screens remain intact, and that Environment can be started again explicitly. A mere disconnect or unknown platform state preserves its sessions. V2 shared-folder recovery exhaustion stops host retries and reports that the Environment must be stopped and started to restore sharing, preserving the VM and its other work. Old v1 sharing still fails its VM closed: update the stopped Environment's guest components through the existing verified update flow to gain v2 recovery. The APK alone cannot retrofit an installed old guest. Android/OEM process termination and Doze remain platform limits; optional user-controlled battery exemption and the persisted wake policy reduce risk but do not restore dead processes.

USB and host-tool UI polling stops with Activity visibility/service unbinding and uses ten-second intervals when no approvals or active operations need updates. Their current AIDL contract has no state-change callback, so bounded polling is retained. Memory polling runs only while its tool and Activity are visible and slows to at least fifteen seconds for unchanged snapshots. These UI polling policies never own or suspend the underlying operations.

## Persistent environments

Native/Rootless Data backup exports home configuration with optional Profiles and Workspace. Rootless Debian/Ubuntu/Arch Full backup additionally preserves rootfs and package database. Both require quiescent target storage; Rootless must be stopped and backup never terminates sessions or processes. Legacy shared Workspace is opt-in and requires all its users to be idle; restoring it creates a private copy. Imports always create new identities after staged verification. Data-restored Rootless environments require an explicit base installation and retain the source hardlink storage semantics; Full restores retain the installed rootfs. Temporary data, download caches and terminal/session state are excluded. See [BACKUP_RESTORE.md](BACKUP_RESTORE.md) for the exact format and limitations.

Environment UUIDs identify persistent execution contexts independently of profiles and sessions. The service reuses one backend per Environment; profiles select how to enter it and sessions retain immutable v2 Environment snapshots. Storage identities and pre-existing Rootless workspace data remain preserved; automatic `/workspace` creation and binding are removed. See `ARCHITECTURE.md` for identity migration and conservative lifecycle/deletion rules. Native/Rootless PTYs survive UI detach but cannot survive runtime-owner death; reconnecting UI or registry instances must not fabricate lost processes.

Stopping an idle AVF environment affects only that VM and its connection. A vsock reset or invalid frame disconnects that client without terminating the shared runtime process, other AVF environments, or Native/Userspace Linux sessions, including Ubuntu. Pending requests fail promptly, and unrelated sessions retain their terminal state and input routing.

## Local services

Local services are available under AVF Linux settings, whose category and search results require AVF privileges. Native and Userspace Linux manual service registration is removed. Older manual preference entries are ignored; saved AVF host-port mappings remain readable. AVF owners each have their own event-driven 40502 report connection and loopback forwarding state. New images add address-aware snapshots and a TCP proxy on 40504; older images remain discoverable with forwarding unavailable. Explicit host-port mappings are persisted independently from transient observations. Disconnect/stop closes only that Environment's host listeners, and Activity navigation/recreation cannot stop sessions or forwarding. General listener enumeration, CLI registration, service control and health checks are deferred.

Shared directory settings apply to new Native/Rootless sessions only. Native receives a JSON name-to-host-path map in `TERM_SHARED_FOLDERS`; Rootless uses `/mnt/term-shares/<name>`. Existing sessions keep their original bindings, including older sessions launched with `/workspace`. Environment and logical Workspace deletion preserve shared directory data. Existing UUID workspace directories remain at their original paths after Environment deletion; unresolved symlinks/emulated links and interrupted conversion journals block deletion. Existing legacy data is preserved; Shared Directory settings do not expose legacy `/workspace` import or ZIP-export options.

New AVF images include `droid-file-transfer.service` on host-CID-only vsock 40505, running as `droid` with a fixed transfer root under its home. A running VM and explicit folder/Environment connection are required; transfer never boots a VM. Each file is a separate copy, at most 64 MiB with a two-minute host deadline. Old images without the endpoint report unavailable; copies never pretend to synchronize files. Cancellation and connection loss preserve existing destination files, although a verified copy committed just before a lost acknowledgement may exist and must be inspected before retry.

AVF connected folders require a verified `shareBrokerVersion=1` or `2` image and a non-protected VM. The app opens a boot-owned control stream and one SFTP v3 stream per selected UUID through host-initiated vsock 40506. The guest accepts host CID 2 only and runs passive SSHFS as UID/GID 1000 at `/mnt/term-shares/<name>`. Each host server pins one app-private UUID directory; guest messages never choose a host root. Parent walks use no-follow directory capabilities, content/metadata operations reject special files and hardlinked leaves, and symlinks are returned literally for guest-side resolution. No connected-folder `SharedPath` or index export is created. Optional whole-`/sdcard` virtiofs remains a separate capability. SSHFS uses synchronous writes, direct I/O and disabled directory/attribute caches; native writes are observed on subsequent guest reads. Cross-runtime advisory locks and hardlinks are unsupported. Startup waits for all mounts. Broker v1 disconnects power off that VM; v2 reconnects within a 60-second authority lease, then denies failed-share I/O behind sealed underlying mount guards while preserving sessions. Startup/guard-proof failure remains fatal. Name/connection changes require stop/start and durable leases protect active data. The 20261020-r1 images introduced broker v1. Recovery-capable images add broker v2 and session resume; existing disks remain unchanged until an explicit stopped-Environment update. Maintenance-capable images with matching kernels can receive a component update; other transitions follow `AVF_UPDATES.md`.

AVF resource settings expose Single CPU (new default) and All host CPUs, matching the actual platform API. The old numeric values 2–16 continue to select host topology. Memory 0 selects an automatic 1–4GiB budget capped by one third of total and half of available RAM, refusing automatic start if less than 1GiB can be provided; existing manual budgets remain unchanged. Saving affects the next start. Memory diagnostics observes guest RAM, swap, load and memory pressure separately from Android app PSS; old guests need a verified component update to supply these optional metrics. The diagnostic screen polls only while visible, at 15-second intervals.

Updated guest components remove blocking session I/O and reduce replay-copy and idle port-scan costs. They require a verified component/image update; installing an APK does not modify an existing guest. Host replay allocation and SFTP copy improvements apply with the APK. Sharing cache-denial settings and recovery/authority leases are preserved. Idle port discovery may take up to ten seconds. Image startup continues full SHA-256 verification with lower temporary allocation; the first disk read and cryptographic work remain necessary.


## AVF responsiveness and recovery boundaries

The APK publishes successful session mutations from local authoritative state,
without waiting for unrelated Environment lists. LIST calls and reconnect
attempts run independently per owner; late list replies cannot resurrect a
terminated session. Input preserves per-session order while allowing sibling
sessions to make progress. Request budgets are 10 seconds on both transport
versions. A completed send followed by an ordinary response timeout/cancellation
leaves siblings connected and reports an unknown result, without retrying input.
Partial frames, unconfirmed creation and ordered resize boundaries still invalidate the
connection. Known raw recovery rejects new requests promptly rather than queuing
them for the full 60-second recovery lease. A disconnected VM cannot truthfully
confirm termination; its session remains visible until owner proof is available.

Updated guest components replace the Python session relay with native Rust,
accept a token-scoped explicit release, and separate PTY EOF from process exit.
These changes require a verified stopped-Environment component/image update;
the APK does not overwrite installed disks. Old guests remain connectable and
retain their existing lease policy when optional release is unsupported.
The resource policy and saved vCPU/memory choices are unchanged by this revision.
For the local transport measurement, see `AVF_NOTES.md`.


## Sessions when an Environment stops

Confirmed Environment stop removes its sessions and terminal buffers, including
abnormal VM loss. Session routing, queued input, resize requests, UI callbacks,
notifications, launch metadata and Workspace membership are cleaned up together.
No interrupted/history tab is retained or restored. A successful owner LIST that
no longer contains a known session also removes it; late events cannot revive it.
Normal process exit while the Environment remains available keeps the existing
EXITED behavior. Explicit Environment Stop still requires an idle owner.
Transport disconnection alone preserves sessions for recovery; an unknown owner
is never treated as stopped. Healthy sibling owners continue independently.
These lifecycle changes are host-only and need no guest image update.

The 2026-10-29 follow-up keeps the single-CPU default pending matched-device
measurements, removes repeated global queue scans between buffered media slices,
and limits the direct frame flow to eight prefetched frames. Media short reads
yield after one read call with at most two carried raw bytes. A slow filesystem
syscall can still delay the guest loop; this does not promise a wall-clock I/O
deadline. See the measured decisions in [AVF_NOTES.md](AVF_NOTES.md#measured-simplification-candidates-2026-10-29).
