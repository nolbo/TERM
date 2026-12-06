/* Behaviour checks run as a guest program. Each group is selected by name;
 * the exit status is the number of failed checks. Groups marked "guest"
 * assert the guest view of the test root and are meaningless natively. */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <limits.h>
#include <pthread.h>
#include <setjmp.h>
#include <signal.h>
#include <spawn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/auxv.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <sys/xattr.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <dirent.h>
#include <sys/wait.h>
#include <unistd.h>

static int failures;
#define CHECK(cond) \
    do { \
        if (!(cond)) { \
            failures++; \
            printf("  FAIL %s:%d: %s (errno %d)\n", __FILE__, __LINE__, #cond, errno); \
        } \
    } while (0)
/* The call must fail with exactly this errno. */
#define FAILS(call, code) \
    do { \
        errno = 0; \
        long result_ = (long)(call); \
        if (result_ != -1 || errno != (code)) { \
            failures++; \
            printf("  FAIL %s:%d: %s gave %ld errno %d, want errno %d\n", __FILE__, __LINE__, #call, result_, errno, code); \
        } \
    } while (0)

extern char **environ;
static const char *self;

static int slurp(const char *path, char *out, size_t size) {
    int fd = open(path, O_RDONLY);
    if (fd < 0) return -1;
    ssize_t got = read(fd, out, size - 1);
    close(fd);
    if (got < 0) return -1;
    out[got] = 0;
    return (int)got;
}

static int put(const char *path, const char *text);
static int holds(const char *path, const char *text);

/* The effective capabilities of this process, low word. */
static unsigned cap_effective(void) {
    struct { unsigned version; int pid; } header = {0x20080522, 0};
    struct { unsigned effective, permitted, inheritable; } data[2] = {{0}};
    return syscall(SYS_capget, &header, data) == 0 ? data[0].effective : ~0u;
}

/* The NoNewPrivs value in a status file, or -1. */
static int status_no_new_privs(const char *path) {
    char text[8192], *line;
    if (slurp(path, text, sizeof text) <= 0 || !(line = strstr(text, "NoNewPrivs:"))) return -1;
    return atoi(line + strlen("NoNewPrivs:"));
}

enum { CAP_CHOWN = 0, CAP_KILL = 5 };

/* The text after "<field>:\t" on a status line, without the newline. */
static int status_line(const char *path, const char *field, char *out, size_t size) {
    char text[8192], key[32], *line;
    snprintf(key, sizeof key, "\n%s:\t", field);
    if (slurp(path, text, sizeof text) <= 0 || !(line = strstr(text, key))) return 0;
    line += strlen(key);
    size_t len = strcspn(line, "\n");
    if (len >= size) return 0;
    memcpy(out, line, len);
    out[len] = 0;
    return 1;
}

static int status_is(const char *path, const char *field, const char *wanted) {
    char value[256];
    return status_line(path, field, value, sizeof value) && !strcmp(value, wanted);
}

static volatile int thread_flag = -1, thread_go, thread_done;
static void *flag_thread(void *unused) {
    (void)unused;
    while (!thread_go) usleep(1000);
    thread_flag = prctl(PR_GET_NO_NEW_PRIVS, 0, 0, 0, 0);
    while (!thread_done) usleep(1000);
    return 0;
}
static void *report_flag(void *unused) {
    (void)unused;
    thread_flag = prctl(PR_GET_NO_NEW_PRIVS, 0, 0, 0, 0);
    return 0;
}
static void *spawn_from_thread(void *unused) {
    pthread_t inner;
    (void)unused;
    pthread_create(&inner, 0, report_flag, 0);
    pthread_join(inner, 0);
    return 0;
}
static int thread_tid;
static void *tid_thread(void *unused) {
    (void)unused;
    thread_tid = (int)syscall(SYS_gettid);
    while (!thread_done) usleep(1000);
    return 0;
}
static void on_usr1(int signal) { (void)signal; }

/* Copies this program to `path` and gives the copy the mode `mode`. */
static int install_self(const char *path, mode_t mode) {
    char block[65536];
    ssize_t got = 0;
    int in = open(self, O_RDONLY), out = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0700);
    while (in >= 0 && out >= 0 && (got = read(in, block, sizeof block)) > 0) {
        if (write(out, block, got) != got) got = -1;
    }
    if (in >= 0) close(in);
    if (out >= 0) close(out);
    return in < 0 || out < 0 || got < 0 ? -1 : chmod(path, mode);
}

static int wait_status(pid_t pid) {
    int status = -1;
    while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
    return status;
}

/* --- guest: the root cannot be left ------------------------------------ */
static void paths(void) {
    char text[64], link[PATH_MAX];
    struct stat st, lst;

    CHECK(slurp("/etc/target", text, sizeof text) > 0 && !strcmp(text, "inside\n"));
    CHECK(slurp("/../../../etc/target", text, sizeof text) > 0 && !strcmp(text, "inside\n"));
    CHECK(slurp("/links/absolute", text, sizeof text) > 0 && !strcmp(text, "inside\n"));
    CHECK(slurp("/links/climbing", text, sizeof text) > 0 && !strcmp(text, "inside\n"));
    CHECK(slurp("/links/dir/target", text, sizeof text) > 0 && !strcmp(text, "inside\n"));
    CHECK(slurp("/links/chain", text, sizeof text) > 0 && !strcmp(text, "inside\n"));

    ssize_t len = readlink("/links/absolute", link, sizeof link);
    CHECK(len == 11 && !memcmp(link, "/etc/target", 11));
    CHECK(lstat("/links/absolute", &lst) == 0 && S_ISLNK(lst.st_mode));
    CHECK(stat("/links/absolute", &st) == 0 && S_ISREG(st.st_mode));
    CHECK(stat("/etc/target", &lst) == 0 && lst.st_ino == st.st_ino);

    FAILS(open("/links/absolute", O_RDONLY | O_NOFOLLOW), ELOOP);
    FAILS(open("/links/absolute", O_WRONLY | O_CREAT | O_EXCL, 0600), EEXIST);
    FAILS(open("/links/loop", O_RDONLY), ELOOP);
    FAILS(open("/links/dangling", O_RDONLY), ENOENT);
    FAILS(open("/etc/target/", O_RDONLY), ENOTDIR);
    FAILS(open("/etc/target/..", O_RDONLY), ENOTDIR);
    FAILS(open("/etc/target/x", O_RDONLY), ENOTDIR);
    FAILS(open("/nowhere/../etc/target", O_RDONLY), ENOENT);
    FAILS(open("", O_RDONLY), ENOENT);
    FAILS(stat("/etc/missing", &st), ENOENT);

    /* Creation through a dangling link creates the target, inside. */
    unlink("/tmp/made");
    int fd = open("/links/dangling-tmp", O_WRONLY | O_CREAT, 0600);
    CHECK(fd >= 0);
    if (fd >= 0) close(fd);
    CHECK(stat("/tmp/made", &st) == 0);
    unlink("/tmp/made");

    CHECK(chdir("/") == 0 && chdir("..") == 0);
    CHECK(getcwd(link, sizeof link) && !strcmp(link, "/"));
    CHECK(chdir("/links/dir") == 0 && getcwd(link, sizeof link) && !strcmp(link, "/etc"));
    CHECK(slurp("target", text, sizeof text) > 0);
    CHECK(slurp("../etc/target", text, sizeof text) > 0);
    CHECK(realpath("/links/chain", link) && !strcmp(link, "/etc/target"));

    int dir = open("/etc", O_RDONLY | O_DIRECTORY);
    CHECK(dir >= 0);
    CHECK(fstatat(dir, "target", &st, 0) == 0);
    CHECK(fstatat(dir, "../../../etc/target", &st, 0) == 0);
    CHECK(fstatat(dir, "", &st, AT_EMPTY_PATH) == 0 && S_ISDIR(st.st_mode));
    fd = openat(dir, "../links/absolute", O_RDONLY);
    CHECK(fd >= 0);
    if (fd >= 0) close(fd);
    close(dir);
    FAILS(fstatat(-1, "target", &st, 0), EBADF);
    CHECK(chdir("/") == 0);
}

/* --- ordinary file operations ------------------------------------------ */
static void files(void) {
    struct stat st;
    char text[64];
    CHECK(mkdir("/tmp/work", 0755) == 0 || errno == EEXIST);
    CHECK(chdir("/tmp/work") == 0);
    int fd = open("a", O_WRONLY | O_CREAT | O_TRUNC, 0644);
    CHECK(fd >= 0 && write(fd, "data\n", 5) == 5 && close(fd) == 0);
    CHECK(rename("a", "b") == 0);
    FAILS(stat("a", &st), ENOENT);
    CHECK(symlink("b", "c") == 0);
    CHECK(slurp("c", text, sizeof text) == 5);
    CHECK(symlink("/tmp/work/b", "d") == 0 && slurp("d", text, sizeof text) == 5);
    CHECK(access("b", R_OK | W_OK) == 0);
    FAILS(access("zz", F_OK), ENOENT);
    CHECK(chmod("b", 0600) == 0 && stat("b", &st) == 0 && (st.st_mode & 0777) == 0600);
    CHECK(truncate("b", 2) == 0 && stat("b", &st) == 0 && st.st_size == 2);
    CHECK(mkdir("sub", 0700) == 0 && rename("b", "sub/b") == 0);
    FAILS(rmdir("sub"), ENOTEMPTY);
    FAILS(unlink("sub"), EISDIR);
    FAILS(mkdir("sub", 0700), EEXIST);
    CHECK(unlink("sub/b") == 0 && rmdir("sub") == 0);
    CHECK(unlink("c") == 0 && unlink("d") == 0);
    CHECK(mkdir("gone", 0700) == 0 && chdir("gone") == 0 && rmdir("/tmp/work/gone") == 0);
    FAILS(getcwd(text, sizeof text) ? 0 : -1, ENOENT);
    CHECK(chdir("/") == 0 && rmdir("/tmp/work") == 0);
}

/* --- guest: procfs names guest paths ------------------------------------ */
static void procfs(void) {
    char link[PATH_MAX], want[PATH_MAX];
    struct stat a, b;
    ssize_t len = readlink("/proc/self/exe", link, sizeof link - 1);
    CHECK(len > 0);
    link[len > 0 ? len : 0] = 0;
    CHECK(realpath(self, want) && !strcmp(link, want));
    CHECK(stat("/proc/self/exe", &a) == 0 && stat(want, &b) == 0 && a.st_ino == b.st_ino);
    int fd = open("/proc/self/exe", O_RDONLY);
    CHECK(fd >= 0 && fstat(fd, &a) == 0 && a.st_ino == b.st_ino);
    close(fd);

    CHECK(chdir("/etc") == 0);
    len = readlink("/proc/self/cwd", link, sizeof link - 1);
    CHECK(len == 4 && !memcmp(link, "/etc", 4));
    fd = open("/etc/target", O_RDONLY);
    snprintf(want, sizeof want, "/proc/self/fd/%d", fd);
    len = readlink(want, link, sizeof link - 1);
    CHECK(len == 11 && !memcmp(link, "/etc/target", 11));
    close(fd);
    CHECK(slurp("/proc/self/cwd/target", link, sizeof link) > 0);
    /* A handle on the procfs link itself reads back the same target. */
    fd = open("/etc/target", O_RDONLY);
    snprintf(want, sizeof want, "/proc/self/fd/%d", fd);
    int handle = open(want, O_PATH | O_NOFOLLOW);
    len = readlinkat(handle, "", link, sizeof link - 1);
    CHECK(handle >= 0 && len == 11 && !memcmp(link, "/etc/target", 11));
    close(handle);
    close(fd);
    CHECK(chdir("/") == 0);

    /* Another process of the session answers for its own program. */
    pid_t pid = fork();
    if (pid == 0) {
        pause();
        _exit(0);
    }
    snprintf(want, sizeof want, "/proc/%d/exe", (int)pid);
    len = readlink(want, link, sizeof link - 1);
    link[len > 0 ? len : 0] = 0;
    CHECK(len > 0 && realpath(self, want) && !strcmp(link, want));
    kill(pid, SIGKILL);
    wait_status(pid);
}

/* --- guest: identity ---------------------------------------------------- */
static void identity(void) {
    struct stat st;
    char text[16];
    uid_t r, e, s;
    gid_t groups[8];
    CHECK(getuid() == 0 && geteuid() == 0 && getgid() == 0 && getegid() == 0);
    CHECK(stat(self, &st) == 0 && st.st_uid == 0 && st.st_gid == 0);
    CHECK(getgroups(8, groups) == 1 && groups[0] == 0);
    CHECK(chown("/etc/target", 12, 34) == 0);

    /* Root may fill a directory whatever its permission bits, as dpkg
     * expects. (A user namespace on this host cannot show it: AppArmor
     * withholds the capabilities.) */
    CHECK(mkdir("/tmp/closed", 0) == 0);
    int fd = open("/tmp/closed/f", O_WRONLY | O_CREAT | O_EXCL, 0);
    CHECK(fd >= 0 && write(fd, "x", 1) == 1 && close(fd) == 0);
    CHECK(chmod("/tmp/closed", 0500) == 0 && mkdir("/tmp/closed/sub", 0755) == 0 && rmdir("/tmp/closed/sub") == 0);
    /* ...and open files whatever theirs, as dpkg's fsync pass does. */
    CHECK(chmod("/tmp/closed/f", 0440) == 0);
    fd = open("/tmp/closed/f", O_WRONLY);
    CHECK(fd >= 0 && write(fd, "y", 1) == 1 && fsync(fd) == 0 && close(fd) == 0);
    CHECK(chmod("/tmp/closed/f", 0) == 0 && slurp("/tmp/closed/f", text, sizeof text) == 1 && !strcmp(text, "y"));
    struct stat closed;
    CHECK(stat("/tmp/closed/f", &closed) == 0 && (closed.st_mode & 07777) == 0);
    CHECK(access("/tmp/closed/f", R_OK | W_OK) == 0);
    FAILS(access("/tmp/closed/f", X_OK), EACCES);
    CHECK(unlink("/tmp/closed/f") == 0 && rmdir("/tmp/closed") == 0);
    FAILS(chown("/etc/missing", 12, 34), ENOENT);
    /* setpriv --reuid --regid --init-groups: users first, then groups
     * through a capability kept across the change. */
    pid_t pid = fork();
    if (pid == 0) {
        struct { unsigned version; int pid; } header = {0x20080522, 0};
        struct { unsigned effective, permitted, inheritable; } data[2];
        int bad = 0;
        bad += prctl(PR_SET_KEEPCAPS, 1, 0, 0, 0) != 0;
        bad += setresuid(7, 7, 7) != 0;
        bad += setresgid(9, 9, 9) != -1;
        bad += syscall(SYS_capget, &header, data) != 0 || data[0].effective != 0 || !(data[0].permitted & (1 << 6));
        data[0].effective = 1 << 6;
        bad += syscall(SYS_capset, &header, data) != 0;
        bad += setresgid(9, 9, 9) != 0 || getegid() != 9;
        data[0].effective = data[0].permitted = data[1].effective = data[1].permitted = 0;
        bad += syscall(SYS_capset, &header, data) != 0;
        bad += setresgid(0, 0, 0) != -1;
        _exit(bad);
    }
    int status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);

    pid = fork();
    if (pid == 0) {
        /* Children keep the credentials; dropping them is one way. */
        int bad = 0;
        bad += setgid(100) != 0;
        bad += setuid(1000) != 0;
        bad += getuid() != 1000 || geteuid() != 1000 || getgid() != 100;
        bad += getresuid(&r, &e, &s) != 0 || s != 1000;
        bad += setuid(0) != -1 || errno != EPERM;
        /* ...and survive an exec. */
        if (!bad) execl(self, self, "whoami", "1000", (char *)0);
        _exit(40 + bad);
    }
    status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    CHECK(getuid() == 0);

    /* A set-user-ID program runs with its owner's effective id whoever
     * starts it, which is how sudo and su work for an ordinary user. */
    CHECK(install_self("/tmp/setid", 04755) == 0);
    CHECK(prctl(PR_GET_NO_NEW_PRIVS, 0, 0, 0, 0) == 0);
    FAILS(prctl(PR_SET_NO_NEW_PRIVS, 0, 0, 0, 0), EINVAL);
    pid = fork();
    if (pid == 0) {
        if (setgid(1000) || setuid(1000)) _exit(41);
        execl("/tmp/setid", "setid", "ids", "1000", "0", "1000", "1", "0", (char *)0);
        _exit(42);
    }
    status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);

    /* The bits of a script are ignored; those of its interpreter count. */
    CHECK(put("/tmp/setid-script", "#!/t/suite same-ids\n") == 0 && chmod("/tmp/setid-script", 06755) == 0);
    pid = fork();
    if (pid == 0) {
        if (setgid(1000) || setuid(1000)) _exit(41);
        execl("/tmp/setid-script", "setid-script", (char *)0);
        _exit(42);
    }
    status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);

    /* Another owner and group, started by root; without group execute the
     * set-group-ID bit confers nothing. */
    CHECK(chown("/tmp/setid", 7, 42) == 0 && chmod("/tmp/setid", 06755) == 0);
    pid = fork();
    if (pid == 0) {
        execl("/tmp/setid", "setid", "ids", "0", "7", "42", "1", "0", (char *)0);
        _exit(42);
    }
    status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    CHECK(chmod("/tmp/setid", 02745) == 0);
    pid = fork();
    if (pid == 0) {
        execl("/tmp/setid", "setid", "ids", "0", "0", "0", "0", "0", (char *)0);
        _exit(42);
    }
    status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);

    /* A process that gave up new privileges gets none, and stays so. */
    CHECK(chown("/tmp/setid", 0, 0) == 0 && chmod("/tmp/setid", 04755) == 0);
    pid = fork();
    if (pid == 0) {
        if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) || prctl(PR_GET_NO_NEW_PRIVS, 0, 0, 0, 0) != 1) _exit(40);
        if (setgid(1000) || setuid(1000)) _exit(41);
        execl("/tmp/setid", "setid", "ids", "1000", "1000", "1000", "0", "1", (char *)0);
        _exit(42);
    }
    status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    CHECK(prctl(PR_GET_NO_NEW_PRIVS, 0, 0, 0, 0) == 0);
    CHECK(unlink("/tmp/setid") == 0 && unlink("/tmp/setid-script") == 0);

    /* The status file shows the process's own flag, for itself, its
     * threads and other processes, and opens as the file it stands for. */
    char path[64], link[PATH_MAX];
    CHECK(status_no_new_privs("/proc/self/status") == 0);
    snprintf(path, sizeof path, "/proc/%d/task/%d/status", getpid(), (int)syscall(SYS_gettid));
    CHECK(status_no_new_privs(path) == 0);
    int probe = open("/dev/null", O_RDONLY);
    close(probe);
    int status_fd = open("/proc/self/status", O_RDONLY);
    struct stat by_fd, by_path;
    CHECK(status_fd == probe);
    CHECK(fstat(status_fd, &by_fd) == 0 && stat("/proc/self/status", &by_path) == 0);
    CHECK(by_fd.st_dev == by_path.st_dev && by_fd.st_ino == by_path.st_ino && by_fd.st_size == 0 && by_fd.st_nlink == 1);
    snprintf(path, sizeof path, "/proc/self/fd/%d", status_fd);
    ssize_t link_len = readlink(path, link, sizeof link - 1);
    if (link_len > 0) link[link_len] = 0;
    snprintf(path, sizeof path, "/proc/%d/status", getpid());
    CHECK(link_len > 0 && !strcmp(link, path));
    FAILS(write(status_fd, "x", 1), EBADF);
    close(status_fd);
    int ready[2], hold[2];
    CHECK(pipe(ready) == 0 && pipe(hold) == 0);
    pid_t holder = fork();
    if (holder == 0) {
        char byte = 0;
        if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0)) _exit(40);
        if (status_no_new_privs("/proc/self/status") != 1) _exit(41);
        /* Another child inherits it across fork and exec. */
        pid_t inner = fork();
        if (inner == 0) {
            execl(self, self, "ids", "0", "0", "0", "0", "1", (char *)0);
            _exit(42);
        }
        status = wait_status(inner);
        if (!WIFEXITED(status) || WEXITSTATUS(status) != 0) _exit(43);
        if (write(ready[1], "r", 1) != 1 || read(hold[0], &byte, 1) != 1) _exit(44);
        _exit(0);
    }
    char byte = 0;
    CHECK(read(ready[0], &byte, 1) == 1);
    snprintf(path, sizeof path, "/proc/%d/status", holder);
    CHECK(status_no_new_privs(path) == 1);
    snprintf(path, sizeof path, "/proc/%d/status", getppid());
    CHECK(status_no_new_privs(path) == 0);
    CHECK(write(hold[1], "g", 1) == 1);
    status = wait_status(holder);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    close(ready[0]); close(ready[1]); close(hold[0]); close(hold[1]);
    CHECK(status_no_new_privs("/proc/self/status") == 0);

    /* Status files show the guest's identity, capabilities and signal
     * dispositions, for this process and for another. */
    CHECK(status_is("/proc/self/status", "Uid", "0\t0\t0\t0") && status_is("/proc/self/status", "Gid", "0\t0\t0\t0"));
    CHECK(status_is("/proc/self/status", "CapEff", "000001ffffffffff") && status_is("/proc/self/status", "CapBnd", "000001ffffffffff"));
    CHECK(status_is("/proc/self/status", "CapAmb", "0000000000000000") && status_is("/proc/self/status", "CapInh", "0000000000000000"));
    char mask[32];
    CHECK(status_line("/proc/self/status", "SigCgt", mask, sizeof mask) && !(strtoull(mask, 0, 16) & (1ull << (SIGSYS - 1) | 1ull << (SIGSEGV - 1))));
    CHECK(pipe(ready) == 0 && pipe(hold) == 0);
    holder = fork();
    if (holder == 0) {
        gid_t groups[] = {27, 1000};
        char byte;
        signal(SIGUSR1, on_usr1);
        signal(SIGUSR2, SIG_IGN);
        if (setgroups(2, groups) || setresgid(100, 100, 100) || setresuid(1000, 1000, 1000)) _exit(40);
        if (!status_is("/proc/self/status", "Uid", "1000\t1000\t1000\t1000") || !status_is("/proc/self/status", "Gid", "100\t100\t100\t100")) _exit(41);
        if (!status_is("/proc/self/status", "Groups", "27 1000 ") || !status_is("/proc/self/status", "CapPrm", "0000000000000000")) _exit(42);
        if (write(ready[1], "r", 1) != 1 || read(hold[0], &byte, 1) != 1) _exit(43);
        _exit(0);
    }
    CHECK(read(ready[0], &byte, 1) == 1);
    snprintf(path, sizeof path, "/proc/%d/status", holder);
    CHECK(status_is(path, "Uid", "1000\t1000\t1000\t1000") && status_is(path, "Groups", "27 1000 "));
    CHECK(status_is(path, "CapEff", "0000000000000000") && status_is(path, "CapBnd", "000001ffffffffff"));
    CHECK(status_line(path, "SigCgt", mask, sizeof mask) && (strtoull(mask, 0, 16) & 1ull << (SIGUSR1 - 1)) && !(strtoull(mask, 0, 16) & 1ull << (SIGSYS - 1)));
    CHECK(status_line(path, "SigIgn", mask, sizeof mask) && (strtoull(mask, 0, 16) & 1ull << (SIGUSR2 - 1)));
    {
        struct { unsigned version; int pid; } header = {0x20080522, holder};
        struct { unsigned effective, permitted, inheritable; } data[2] = {{1, 1, 1}, {1, 1, 1}};
        CHECK(syscall(SYS_capget, &header, data) == 0 && data[0].effective == 0 && data[0].permitted == 0 && data[1].effective == 0);
        header.pid = getpid();
        CHECK(syscall(SYS_capget, &header, data) == 0 && data[0].effective == ~0u);
    }
    CHECK(write(hold[1], "g", 1) == 1);
    status = wait_status(holder);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    close(ready[0]); close(ready[1]); close(hold[0]); close(hold[1]);

    /* Ambient capabilities survive exec of a plain program for a user. */
    pid = fork();
    if (pid == 0) {
        struct { unsigned version; int pid; } header = {0x20080522, 0};
        struct { unsigned effective, permitted, inheritable; } data[2] = {{1u << 13, 1u << 13, 1u << 13}, {0, 0, 0}};
        if (prctl(PR_SET_KEEPCAPS, 1, 0, 0, 0) || setresuid(1000, 1000, 1000)) _exit(40);
        if (syscall(SYS_capset, &header, data)) _exit(41);
        if (prctl(PR_CAP_AMBIENT, PR_CAP_AMBIENT_RAISE, 13, 0, 0) || prctl(PR_CAP_AMBIENT, PR_CAP_AMBIENT_IS_SET, 13, 0, 0) != 1) _exit(42);
        if (prctl(PR_CAP_AMBIENT, PR_CAP_AMBIENT_RAISE, 12, 0, 0) != -1 || errno != EPERM) _exit(43);
        if (!status_is("/proc/self/status", "CapAmb", "0000000000002000")) _exit(44);
        execl(self, self, "caps", "1000", "2000", "0", (char *)0);
        _exit(45);
    }
    status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    /* The bounding set: root drops from it, and exec no longer grants it. */
    pid = fork();
    if (pid == 0) {
        if (prctl(PR_CAPBSET_DROP, CAP_CHOWN, 0, 0, 0) || prctl(PR_CAPBSET_READ, CAP_CHOWN, 0, 0, 0) != 0) _exit(40);
        if (prctl(PR_CAPBSET_READ, CAP_KILL, 0, 0, 0) != 1 || !status_is("/proc/self/status", "CapBnd", "000001fffffffffe")) _exit(41);
        execl(self, self, "caps", "0", "fffffffe", "0", (char *)0);
        _exit(42);
    }
    status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    pid = fork();
    if (pid == 0) _exit(setuid(1000) || prctl(PR_CAPBSET_DROP, CAP_CHOWN, 0, 0, 0) != -1 || errno != EPERM);
    status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);

    /* "No new privileges" belongs to a thread: set with another thread
     * running, it is not that thread's, and new threads take their
     * creator's. */
    pid = fork();
    if (pid == 0) {
        pthread_t other, inner, later;
        char task[96];
        thread_flag = -1; thread_go = 0; thread_done = 0;
        if (pthread_create(&other, 0, flag_thread, 0)) _exit(40);
        usleep(20000);
        if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) || prctl(PR_GET_NO_NEW_PRIVS, 0, 0, 0, 0) != 1) _exit(41);
        thread_go = 1;
        while (thread_flag < 0) usleep(1000);
        if (thread_flag != 0) _exit(42);
        thread_flag = -1;
        pthread_create(&inner, 0, report_flag, 0);
        pthread_join(inner, 0);
        if (thread_flag != 1) _exit(43);
        /* A thread made by the thread without the flag has none. */
        thread_done = 1;
        pthread_join(other, 0);
        thread_done = 0;
        thread_flag = -1;
        if (pthread_create(&later, 0, tid_thread, 0)) _exit(44);
        while (!thread_tid) usleep(1000);
        snprintf(task, sizeof task, "/proc/self/task/%d/status", thread_tid);
        if (status_no_new_privs(task) != 1 || status_no_new_privs("/proc/self/status") != 1) _exit(45);
        thread_done = 1;
        pthread_join(later, 0);
        _exit(0);
    }
    status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    pid = fork();
    if (pid == 0) {
        pthread_t other, spawner;
        thread_flag = -1; thread_go = 0; thread_done = 0;
        if (pthread_create(&other, 0, flag_thread, 0)) _exit(40);
        usleep(20000);
        if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0)) _exit(41);
        thread_flag = -1;
        /* spawn_from_thread runs in a thread made by this one (flag set),
         * and the thread it makes inherits the flag. */
        pthread_create(&spawner, 0, spawn_from_thread, 0);
        pthread_join(spawner, 0);
        if (thread_flag != 1) _exit(42);
        thread_go = 1;
        thread_flag = -1;
        while (thread_flag < 0) usleep(1000);
        if (thread_flag != 0) _exit(43);
        thread_done = 1;
        pthread_join(other, 0);
        _exit(0);
    }
    status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);

    /* More processes with the flag than the old table held at once. */
    enum { MANY = 520 };
    static pid_t many[MANY];
    CHECK(pipe(ready) == 0 && pipe(hold) == 0);
    int started = 0;
    for (; started < MANY; started++) {
        many[started] = fork();
        if (many[started] < 0) break;
        if (many[started] == 0) {
            char b;
            close(hold[1]);
            if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) || write(ready[1], "r", 1) != 1) _exit(1);
            _exit(read(hold[0], &b, 1) != 0);
        }
    }
    CHECK(started == MANY);
    for (int i = 0; i < started; i++) CHECK(read(ready[0], &byte, 1) == 1);
    snprintf(path, sizeof path, "/proc/%d/status", many[0]);
    CHECK(status_no_new_privs(path) == 1);
    snprintf(path, sizeof path, "/proc/%d/status", many[started - 1]);
    CHECK(status_no_new_privs(path) == 1);
    close(hold[1]);
    int many_ok = 1;
    for (int i = 0; i < started; i++) {
        status = wait_status(many[i]);
        many_ok &= WIFEXITED(status) && WEXITSTATUS(status) == 0;
    }
    CHECK(many_ok);
    close(ready[0]); close(ready[1]); close(hold[0]);

    /* The ambient set is empty, and asking past the last capability is
     * an error that tools stop at. */
    CHECK(prctl(PR_CAP_AMBIENT, PR_CAP_AMBIENT_IS_SET, 0, 0, 0) == 0);
    FAILS(prctl(PR_CAP_AMBIENT, PR_CAP_AMBIENT_IS_SET, 64, 0, 0), EINVAL);
    FAILS(prctl(PR_CAP_AMBIENT, PR_CAP_AMBIENT_CLEAR_ALL, 1, 0, 0), EINVAL);
    CHECK(prctl(PR_CAP_AMBIENT, PR_CAP_AMBIENT_CLEAR_ALL, 0, 0, 0) == 0);

    /* File capabilities: stored, read back, listed, and taken by exec as
     * Linux takes them; writes and chown drop them, times and modes do not. */
    unsigned char caps[20] = {0x01, 0, 0, 0x02, 0x82, 0, 0, 0}, back[32];
    unsigned char caps3[24] = {0, 0, 0, 0x03, 0x80, 0, 0, 0}, bad[20] = {0};
    char names[256];
    CHECK(install_self("/tmp/capped", 0755) == 0);
    FAILS(getxattr("/tmp/capped", "security.capability", back, sizeof back), ENODATA);
    FAILS(setxattr("/tmp/capped", "security.capability", bad, sizeof bad, 0), EINVAL);
    FAILS(setxattr("/tmp/capped", "security.capability", caps, sizeof caps, XATTR_REPLACE), ENODATA);
    CHECK(setxattr("/tmp/capped", "security.capability", caps, sizeof caps, 0) == 0);
    FAILS(setxattr("/tmp/capped", "security.capability", caps, sizeof caps, XATTR_CREATE), EEXIST);
    CHECK(getxattr("/tmp/capped", "security.capability", 0, 0) == 20);
    FAILS(getxattr("/tmp/capped", "security.capability", back, 8), ERANGE);
    CHECK(getxattr("/tmp/capped", "security.capability", back, sizeof back) == 20 && !memcmp(back, caps, 20));
    ssize_t names_len = listxattr("/tmp/capped", names, sizeof names);
    int listed = 0;
    for (ssize_t at = 0; at < names_len; at += strlen(names + at) + 1) listed |= !strcmp(names + at, "security.capability");
    CHECK(listed && listxattr("/tmp/capped", 0, 0) >= names_len);
    struct stat capped;
    CHECK(stat("/tmp/capped", &capped) == 0 && (capped.st_mode & 07777) == 0755 && capped.st_uid == 0);
    pid = fork();
    if (pid == 0) {
        if (setgid(1000) || setuid(1000)) _exit(41);
        /* An ordinary user may not set them. */
        if (setxattr("/tmp/capped", "security.capability", caps, sizeof caps, 0) != -1 || errno != EPERM) _exit(43);
        execl("/tmp/capped", "capped", "caps", "1000", "82", "1", (char *)0);
        _exit(42);
    }
    status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    /* Revision 3 with root as its root user reads back as revision 2. */
    CHECK(setxattr("/tmp/capped", "security.capability", caps3, sizeof caps3, 0) == 0);
    CHECK(getxattr("/tmp/capped", "security.capability", back, sizeof back) == 20 && back[3] == 0x02 && back[4] == 0x80);
    pid = fork();
    if (pid == 0) {
        if (setgid(1000) || setuid(1000)) _exit(41);
        execl("/tmp/capped", "capped", "caps", "1000", "0", "1", (char *)0);
        _exit(42);
    }
    status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    CHECK(chmod("/tmp/capped", 0700) == 0 && chmod("/tmp/capped", 0755) == 0);
    CHECK(utimensat(AT_FDCWD, "/tmp/capped", 0, 0) == 0);
    CHECK(getxattr("/tmp/capped", "security.capability", back, sizeof back) == 20);
    CHECK(removexattr("/tmp/capped", "security.capability") == 0);
    FAILS(removexattr("/tmp/capped", "security.capability"), ENODATA);
    CHECK(setxattr("/tmp/capped", "security.capability", caps, sizeof caps, 0) == 0);
    CHECK(chown("/tmp/capped", -1, -1) == 0);
    FAILS(getxattr("/tmp/capped", "security.capability", back, sizeof back), ENODATA);
    CHECK(setxattr("/tmp/capped", "security.capability", caps, sizeof caps, 0) == 0);
    int capped_fd = open("/tmp/capped", O_WRONLY | O_APPEND);
    CHECK(capped_fd >= 0 && write(capped_fd, "", 1) == 1 && close(capped_fd) == 0);
    FAILS(getxattr("/tmp/capped", "security.capability", back, sizeof back), ENODATA);
    CHECK(stat("/tmp/capped", &capped) == 0 && (capped.st_mode & 07777) == 0755);
    CHECK(unlink("/tmp/capped") == 0);
}

/* --- guest: the engine's descriptors are out of reach -------------------- */
static void descriptors(void) {
    struct rlimit limit, low = {64, 64}, back;
    for (int fd = 960; fd <= 1023; fd++) {
        FAILS(close(fd), EBADF);
        FAILS(fcntl(fd, F_SETFD, FD_CLOEXEC), EBADF);
        FAILS(dup2(1, fd), EBADF);
    }
    /* Descriptors flow around the island instead of into it. */
    int above = fcntl(1, F_DUPFD, 960);
    CHECK(above >= 1024 && close(above) == 0);
    CHECK(dup2(1, 959) == 959 && close(959) == 0);
    CHECK(dup2(1, 1024) == 1024 && close(1024) == 0);

    int high = fcntl(1, F_DUPFD, 500);
    CHECK(high >= 500);
    CHECK(syscall(SYS_close_range, 3, ~0U, 0) == 0);
    FAILS(fcntl(high, F_GETFD), EBADF);

    /* A limit below the island is reported back, and exec still works. */
    CHECK(getrlimit(RLIMIT_NOFILE, &limit) == 0 && limit.rlim_cur >= 1024);
    CHECK(setrlimit(RLIMIT_NOFILE, &low) == 0);
    CHECK(getrlimit(RLIMIT_NOFILE, &back) == 0 && back.rlim_cur == 64 && back.rlim_max == 64);
    limit.rlim_cur = 64;
    limit.rlim_max = back.rlim_max + 1;
    FAILS(setrlimit(RLIMIT_NOFILE, &limit), EPERM);
    pid_t pid = fork();
    if (pid == 0) {
        execl(self, self, "nofile", "64", (char *)0);
        _exit(99);
    }
    int status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);
}

/* --- processes and threads ---------------------------------------------- */
static void *thread_body(void *arg) {
    struct stat st;
    long sum = 0;
    for (int i = 0; i < 200; i++) sum += stat("/etc/target", &st) == 0;
    return (void *)(sum + (long)arg);
}

static void processes(void) {
    int status;
    pid_t pid = fork();
    if (pid == 0) _exit(31);
    status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 31);

    pid = vfork();
    if (pid == 0) _exit(32);
    status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 32);

    pid = vfork();
    if (pid == 0) {
        execl(self, "renamed", "exit", "33", (char *)0);
        _exit(99);
    }
    status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 33);

    /* A failed exec in a vfork child must leave both sides intact. */
    volatile int marker = 5;
    pid = vfork();
    if (pid == 0) {
        execl("/t/missing", "missing", (char *)0);
        _exit(errno == ENOENT ? 34 : 98);
    }
    status = wait_status(pid);
    CHECK(marker == 5 && WIFEXITED(status) && WEXITSTATUS(status) == 34);

    char *argv[] = {"spawned", "exit", "35", 0};
    CHECK(posix_spawn(&pid, self, 0, 0, argv, environ) == 0);
    status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 35);
    CHECK(posix_spawn(&pid, "/t/missing", 0, 0, argv, environ) == ENOENT);

    pthread_t threads[8];
    for (long i = 0; i < 8; i++) CHECK(pthread_create(&threads[i], 0, thread_body, (void *)i) == 0);
    for (long i = 0; i < 8; i++) {
        void *result = 0;
        CHECK(pthread_join(threads[i], &result) == 0 && (long)result == 200 + i);
    }

    pid = fork();
    if (pid == 0) {
        raise(SIGTERM);
        _exit(0);
    }
    status = wait_status(pid);
    CHECK(WIFSIGNALED(status) && WTERMSIG(status) == SIGTERM);
}

/* --- exec ---------------------------------------------------------------- */
static void run_expect(char *const argv[], const char *want_output, int want_status) {
    int pipefd[2];
    char out[512];
    CHECK(pipe(pipefd) == 0);
    pid_t pid = fork();
    if (pid == 0) {
        dup2(pipefd[1], 1);
        close(pipefd[0]);
        close(pipefd[1]);
        execve(argv[0], argv, environ);
        _exit(100 + errno);
    }
    close(pipefd[1]);
    size_t used = 0;
    ssize_t got;
    while (used < sizeof out - 1 && (got = read(pipefd[0], out + used, sizeof out - 1 - used)) > 0) used += got;
    out[used] = 0;
    close(pipefd[0]);
    int status = wait_status(pid);
    if (!(WIFEXITED(status) && WEXITSTATUS(status) == want_status) || strcmp(out, want_output)) {
        failures++;
        printf("  FAIL exec %s: status %#x output \"%s\"\n", argv[0], status, out);
    }
}

static void exec(void) {
    char *args[] = {(char *)self, "args", "x y", "", "z", 0};
    run_expect(args, "[args][x y][][z]\n", 0);
    char *script[] = {"/t/script", "one", "two", 0};
    run_expect(script, "[args][/t/script][one][two]\n", 0);
    char *with_arg[] = {"/t/script-arg", "one", 0};
    run_expect(with_arg, "[args][fixed arg][/t/script-arg][one]\n", 0);
    char *nested[] = {"/t/script-nested", "n", 0};
    run_expect(nested, "[args][/t/script][/t/script-nested][n]\n", 0);
    char *by_link[] = {"/links/suite", "args", 0};
    run_expect(by_link, "[args]\n", 0);
    /* The process is named after the path it was executed by. */
    char *named[] = {"/links/suite", "comm", 0};
    run_expect(named, "suite\n", 0);
    char *by_script[] = {"/t/script-comm", 0};
    run_expect(by_script, "script-comm\n", 0);
    char *missing[] = {"/t/missing", 0};
    run_expect(missing, "", 100 + ENOENT);
    char *not_exec[] = {"/etc/target", 0};
    run_expect(not_exec, "", 100 + EACCES);
    char *garbage[] = {"/t/garbage", 0};
    run_expect(garbage, "", 100 + ENOEXEC);
    char *directory[] = {"/etc", 0};
    run_expect(directory, "", 100 + EACCES);
    char *bad_interp[] = {"/t/script-missing", 0};
    run_expect(bad_interp, "", 100 + ENOENT);

    /* The environment and a relative program path. */
    setenv("UE2_PROBE", "kept", 1);
    CHECK(chdir("/t") == 0);
    char *env[] = {"./suite", "env", "UE2_PROBE", 0};
    run_expect(env, "kept\n", 0);
    CHECK(chdir("/") == 0);
}

/* --- signals -------------------------------------------------------------- */
static volatile sig_atomic_t seen, opened_in_handler, on_alt_stack;
static char alt_stack[1 << 16];

static void on_signal(int sig, siginfo_t *info, void *context) {
    (void)info;
    (void)context;
    char probe;
    seen = sig;
    /* A trapped call inside a handler whose mask blocks everything. */
    int fd = open("/etc/target", O_RDONLY);
    if (fd >= 0) {
        opened_in_handler++;
        close(fd);
    }
    on_alt_stack = &probe >= alt_stack && &probe < alt_stack + sizeof alt_stack;
}

static void signals(void) {
    struct sigaction action, old;
    sigset_t all, none, pending, current;
    memset(&action, 0, sizeof action);
    action.sa_sigaction = on_signal;
    action.sa_flags = SA_SIGINFO;
    sigfillset(&action.sa_mask);
    CHECK(sigaction(SIGUSR1, &action, 0) == 0);
    CHECK(raise(SIGUSR1) == 0 && seen == SIGUSR1 && opened_in_handler == 1);

    /* Blocking everything must still let trapped calls through. */
    sigfillset(&all);
    sigemptyset(&none);
    CHECK(sigprocmask(SIG_SETMASK, &all, 0) == 0);
    int fd = open("/etc/target", O_RDONLY);
    CHECK(fd >= 0);
    close(fd);
    seen = 0;
    CHECK(raise(SIGUSR1) == 0 && seen == 0);
    CHECK(sigpending(&pending) == 0 && sigismember(&pending, SIGUSR1));
    CHECK(sigprocmask(SIG_SETMASK, &none, &current) == 0 && seen == SIGUSR1);
    CHECK(sigismember(&current, SIGUSR1) && sigismember(&current, SIGTERM));
    CHECK(sigprocmask(SIG_BLOCK, 0, &current) == 0 && !sigismember(&current, SIGUSR1));

    /* A handler on the alternate stack. */
    stack_t stack = {.ss_sp = alt_stack, .ss_size = sizeof alt_stack};
    CHECK(sigaltstack(&stack, 0) == 0);
    action.sa_flags = SA_SIGINFO | SA_ONSTACK;
    CHECK(sigaction(SIGUSR2, &action, 0) == 0);
    opened_in_handler = 0;
    CHECK(raise(SIGUSR2) == 0 && seen == SIGUSR2 && on_alt_stack && opened_in_handler == 1);

    /* The registered action reads back; SIGSYS can be registered too. */
    CHECK(sigaction(SIGUSR2, 0, &old) == 0 && old.sa_sigaction == on_signal && (old.sa_flags & SA_ONSTACK));
    CHECK(sigaction(SIGSYS, &action, 0) == 0);
    CHECK(sigaction(SIGSYS, 0, &old) == 0 && old.sa_sigaction == on_signal);
    fd = open("/etc/target", O_RDONLY);
    CHECK(fd >= 0);
    close(fd);

    /* An interrupted direct call sees the signal: alarm during pause. */
    action.sa_flags = SA_SIGINFO;
    CHECK(sigaction(SIGALRM, &action, 0) == 0);
    seen = 0;
    alarm(1);
    FAILS(pause(), EINTR);
    CHECK(seen == SIGALRM);

    /* Dispositions and the mask across fork and exec. */
    signal(SIGUSR1, SIG_IGN);
    sigset_t one;
    sigemptyset(&one);
    sigaddset(&one, SIGUSR2);
    CHECK(sigprocmask(SIG_SETMASK, &one, 0) == 0);
    pid_t pid = fork();
    if (pid == 0) {
        execl(self, self, "inherited", (char *)0);
        _exit(99);
    }
    int status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    CHECK(sigprocmask(SIG_SETMASK, &none, 0) == 0);
}

/* --- interruption, faults and handler semantics ---------------------------- */
static volatile sig_atomic_t alarms;
static sigjmp_buf recover;

static void count_alarm(int sig) {
    (void)sig;
    alarms++;
}

static void on_fault(int sig) {
    siglongjmp(recover, sig);
}

/* Opens the write end of a FIFO after a delay, from a child. */
static pid_t writer_after(const char *fifo, int seconds) {
    pid_t pid = fork();
    if (pid == 0) {
        sleep(seconds);
        int fd = open(fifo, O_WRONLY);
        _exit(fd >= 0 ? 0 : 1);
    }
    return pid;
}

static void interrupts(void) {
    const char *fifo = "/tmp/ue2-fifo";
    struct sigaction action;
    struct stat st;
    unlink(fifo);
    CHECK(mkfifo(fifo, 0600) == 0);

    /* A handler without SA_RESTART: the blocked open fails with EINTR. */
    memset(&action, 0, sizeof action);
    action.sa_handler = count_alarm;
    CHECK(sigaction(SIGALRM, &action, 0) == 0);
    alarms = 0;
    alarm(1);
    FAILS(open(fifo, O_RDONLY), EINTR);
    CHECK(alarms == 1);

    /* With SA_RESTART the handler runs and the open carries on. */
    action.sa_flags = SA_RESTART;
    CHECK(sigaction(SIGALRM, &action, 0) == 0);
    alarms = 0;
    pid_t writer = writer_after(fifo, 2);
    alarm(1);
    int fd = open(fifo, O_RDONLY);
    CHECK(fd >= 0 && alarms == 1);
    close(fd);
    CHECK(WIFEXITED(wait_status(writer)));

    /* A default action ends a process blocked in open. */
    pid_t pid = fork();
    if (pid == 0) {
        open(fifo, O_RDONLY);
        _exit(0);
    }
    usleep(200000);
    kill(pid, SIGTERM);
    int status = wait_status(pid);
    CHECK(WIFSIGNALED(status) && WTERMSIG(status) == SIGTERM);
    signal(SIGALRM, SIG_DFL);
    CHECK(unlink(fifo) == 0);

    /* Bad pointers fail the call instead of the process. */
    FAILS(syscall(SYS_openat, AT_FDCWD, (char *)8, O_RDONLY), EFAULT);
    FAILS(syscall(SYS_newfstatat, AT_FDCWD, "/etc/target", (struct stat *)8, 0), EFAULT);
    FAILS(syscall(SYS_newfstatat, AT_FDCWD, (char *)-4096L, &st, 0), EFAULT);
    FAILS(syscall(SYS_readlinkat, AT_FDCWD, "/links/absolute", (char *)8, 64), EFAULT);
    FAILS(syscall(SYS_getcwd, (char *)8, 64), EFAULT);
    FAILS(syscall(SYS_rt_sigaction, SIGUSR1, (void *)8, 0, 8), EFAULT);

    /* A guest fault handler sees its own faults. */
    struct sigaction fault = {.sa_handler = on_fault};
    CHECK(sigaction(SIGSEGV, &fault, 0) == 0);
    int caught = sigsetjmp(recover, 1);
    if (caught == 0) *(volatile int *)8 = 1;
    CHECK(caught == SIGSEGV);
    CHECK(sigaction(SIGSEGV, 0, &action) == 0 && action.sa_handler == on_fault);
    signal(SIGSEGV, SIG_DFL);
    CHECK(sigaction(SIGSEGV, 0, &action) == 0 && action.sa_handler == SIG_DFL);

    /* ...and an unhandled fault still ends the process with that signal. */
    pid = fork();
    if (pid == 0) {
        *(volatile int *)8 = 1;
        _exit(0);
    }
    status = wait_status(pid);
    CHECK(WIFSIGNALED(status) && WTERMSIG(status) == SIGSEGV);

    /* SA_RESETHAND: the handler runs once, then the default applies. */
    pid = fork();
    if (pid == 0) {
        struct sigaction once = {.sa_handler = count_alarm, .sa_flags = SA_RESETHAND | SA_RESTART}, back;
        alarms = 0;
        sigaction(SIGUSR1, &once, 0);
        sigaction(SIGUSR1, 0, &back);
        if (!(back.sa_flags & SA_RESETHAND) || !(back.sa_flags & SA_RESTART)) _exit(2);
        raise(SIGUSR1);
        if (alarms != 1) _exit(3);
        sigaction(SIGUSR1, 0, &back);
        if (back.sa_handler != SIG_DFL) _exit(4);
        raise(SIGUSR1);
        _exit(5);
    }
    status = wait_status(pid);
    CHECK(WIFSIGNALED(status) && WTERMSIG(status) == SIGUSR1);

    /* Signals sent while every trapped call runs keep arriving in order. */
    signal(SIGUSR2, count_alarm);
    alarms = 0;
    pid = fork();
    if (pid == 0) {
        for (int i = 0; i < 200; i++) {
            kill(getppid(), SIGUSR2);
            usleep(500);
        }
        _exit(0);
    }
    int opened = 0;
    while (waitpid(pid, &status, WNOHANG) == 0) {
        fd = open("/etc/target", O_RDONLY);
        if (fd >= 0) {
            opened++;
            close(fd);
        } else if (errno != EINTR) {
            break;
        }
    }
    CHECK(opened > 0 && alarms > 0);
    signal(SIGUSR2, SIG_DFL);

    /* The same with an alternate signal stack, as every Go thread has:
     * the trap frame lies on that stack, where the kernel also puts the
     * frame of a signal arriving while the engine works. Register state
     * must survive. */
    static char alt[1 << 16];
    stack_t on_alt = {.ss_sp = alt, .ss_size = sizeof alt};
    CHECK(sigaltstack(&on_alt, 0) == 0);
    struct sigaction storm = {.sa_handler = count_alarm, .sa_flags = SA_ONSTACK | SA_RESTART};
    CHECK(sigaction(SIGUSR2, &storm, 0) == 0);
    alarms = 0;
    pid = fork();
    if (pid == 0) {
        for (int i = 0; i < 3000; i++) {
            kill(getppid(), SIGUSR2);
            usleep(100);
        }
        _exit(0);
    }
    /* Mostly inside trapped calls, with state held in registers, for as
     * long as the signals keep coming. */
    register unsigned long a = 1, b = 2, c3 = 3, d = 5, e = 8, f = 13, g = 21, h = 34;
    long rounds = 0;
    int child_status;
    while (waitpid(pid, &child_status, WNOHANG) == 0 && rounds < 5000000) {
        for (int i = 0; i < 64; i++) {
            struct stat st;
            stat("/etc/target", &st);
            a += b; b += c3; c3 += d; d += e; e += f; f += g; g += h; h += a;
        }
        rounds += 64;
    }
    unsigned long x = 1, y = 2, z = 3, u = 5, v = 8, w = 13, q = 21, r = 34;
    for (long k = 0; k < rounds; k++) { x += y; y += z; z += u; u += v; v += w; w += q; q += r; r += x; }
    int corrupted = x != a || y != b || z != c3 || u != d || v != e || w != f || q != g || r != h;
    CHECK(!corrupted && alarms > 0);
    signal(SIGUSR2, SIG_DFL);
    on_alt.ss_flags = SS_DISABLE;
    sigaltstack(&on_alt, 0);
}

/* --- hard links ------------------------------------------------------------ */
static nlink_t links_of(const char *path) {
    struct stat st;
    return stat(path, &st) == 0 ? st.st_nlink : 0;
}

static ino_t inode_of(const char *path) {
    struct stat st;
    return lstat(path, &st) == 0 ? st.st_ino : 0;
}

static unsigned char type_in_directory(const char *dir, const char *name) {
    unsigned char type = 255;
    DIR *d = opendir(dir);
    struct dirent *entry;
    while (d && (entry = readdir(d))) {
        if (!strcmp(entry->d_name, name)) type = entry->d_type;
    }
    if (d) closedir(d);
    return type;
}

static void hardlinks(void) {
    struct stat st, other;
    char text[16];
    CHECK(mkdir("/tmp/hl", 0755) == 0 && chdir("/tmp/hl") == 0);
    CHECK(put("a", "1") == 0 && chmod("a", 0640) == 0);
    CHECK(link("a", "b") == 0);
    CHECK(links_of("a") == 2 && links_of("b") == 2 && inode_of("a") == inode_of("b"));
    CHECK(lstat("b", &st) == 0 && S_ISREG(st.st_mode) && (st.st_mode & 07777) == 0640 && st.st_size == 1);
    CHECK(type_in_directory(".", "b") == DT_REG);
    CHECK(holds("b", "1") && put("b", "22") == 0 && holds("a", "22"));
    CHECK(chmod("a", 0600) == 0 && stat("b", &st) == 0 && (st.st_mode & 07777) == 0600);
    struct timespec times[2] = {{0, UTIME_OMIT}, {1000000, 0}};
    CHECK(utimensat(AT_FDCWD, "b", times, 0) == 0 && stat("a", &st) == 0 && st.st_mtime == 1000000);
    CHECK(truncate("b", 1) == 0 && holds("a", "2"));
    CHECK(access("b", R_OK | W_OK) == 0);
    int dir = open(".", O_RDONLY | O_DIRECTORY);
    CHECK(linkat(dir, "b", dir, "c", 0) == 0 && links_of("c") == 3);
    CHECK(fstatat(dir, "c", &st, AT_SYMLINK_NOFOLLOW) == 0 && st.st_nlink == 3);
    close(dir);
    struct statx sx;
    CHECK(statx(AT_FDCWD, "c", 0, STATX_BASIC_STATS, &sx) == 0 && sx.stx_nlink == 3 && sx.stx_ino == inode_of("c") && S_ISREG(sx.stx_mode));
    /* A path descriptor that does not follow links still opens the file. */
    int handle = open("c", O_PATH | O_NOFOLLOW);
    CHECK(handle >= 0 && fstat(handle, &st) == 0 && S_ISREG(st.st_mode) && (st.st_mode & 07777) == 0600
          && st.st_size == 1 && st.st_ino == inode_of("c") && st.st_nlink == (getenv("UE2_EMULATED_LINKS") ? 1 : 3));
    close(handle);

    /* Names come and go; the data stays while any name or descriptor does. */
    CHECK(unlink("a") == 0 && links_of("b") == 2 && holds("c", "2"));
    int fd = open("c", O_RDWR);
    /* Known difference: a descriptor on an emulated link counts one name. */
    CHECK(fd >= 0 && fstat(fd, &st) == 0 && st.st_nlink == (getenv("UE2_EMULATED_LINKS") ? 1 : 2));
    CHECK(unlink("b") == 0 && unlink("c") == 0);
    CHECK(fstat(fd, &st) == 0 && st.st_nlink == 0 && pread(fd, text, 1, 0) == 1 && text[0] == '2');
    close(fd);

    /* Replacing a name by rename drops that name only. */
    CHECK(put("x", "x") == 0 && link("x", "y") == 0 && put("z", "z") == 0);
    CHECK(rename("z", "y") == 0 && links_of("x") == 1 && holds("y", "z") && holds("x", "x"));
    CHECK(link("x", "w") == 0 && rename("w", "v") == 0 && links_of("v") == 2 && holds("v", "x"));
    CHECK(unlink("x") == 0 && unlink("v") == 0 && unlink("y") == 0);

    /* The errors of the real call. */
    CHECK(put("e", "e") == 0 && put("f", "f") == 0);
    FAILS(link("e", "f"), EEXIST);
    FAILS(link("missing", "g"), ENOENT);
    CHECK(mkdir("d", 0755) == 0);
    FAILS(link("d", "g"), EPERM);
    CHECK(rmdir("d") == 0 && unlink("e") == 0 && unlink("f") == 0);

    /* A linked program runs, and links survive a directory listing walk. */
    char copy[64];
    snprintf(copy, sizeof copy, "cp %s /tmp/hl/prog", self);
    CHECK(system(copy) == 0 && link("prog", "prog2") == 0);
    CHECK(access("prog2", X_OK) == 0);
    pid_t pid = fork();
    if (pid == 0) {
        execl("/tmp/hl/prog2", "prog2", "exit", "44", (char *)0);
        _exit(99);
    }
    int status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 44);
    CHECK(stat("prog", &st) == 0 && stat("prog2", &other) == 0 && st.st_ino == other.st_ino && st.st_size == other.st_size);
    CHECK(unlink("prog") == 0 && unlink("prog2") == 0);
    CHECK(chdir("/") == 0 && rmdir("/tmp/hl") == 0);
}

/* --- guest: stored ownership, permissions and device nodes ---------------- */
static int owned(const char *path, uid_t uid, gid_t gid, mode_t mode) {
    struct stat st;
    if (lstat(path, &st) != 0) return 0;
    if (st.st_uid != uid || st.st_gid != gid || (st.st_mode & 07777) != mode) {
        printf("  %s: %u:%u %o, want %u:%u %o\n", path, st.st_uid, st.st_gid, st.st_mode & 07777, uid, gid, mode);
        return 0;
    }
    return 1;
}

/* An ordinary user is held to the permission bits the guest sees, not to
 * those of the Android user that owns every file. */
static void permissions(void) {
    struct stat st;
    CHECK(mkdir("/tmp/dac", 0755) == 0 && chmod("/tmp/dac", 0755) == 0);
    CHECK(put("/tmp/dac/secret", "s") == 0 && chmod("/tmp/dac/secret", 0600) == 0);
    CHECK(put("/tmp/dac/public", "p") == 0 && chmod("/tmp/dac/public", 0644) == 0);
    CHECK(put("/tmp/dac/group", "g") == 0 && chown("/tmp/dac/group", 0, 1000) == 0 && chmod("/tmp/dac/group", 0640) == 0);
    CHECK(put("/tmp/dac/open", "o") == 0 && chmod("/tmp/dac/open", 0666) == 0);
    CHECK(mkdir("/tmp/dac/closed", 0700) == 0 && chmod("/tmp/dac/closed", 0700) == 0);
    CHECK(put("/tmp/dac/closed/inside", "i") == 0 && chmod("/tmp/dac/closed/inside", 0644) == 0);
    CHECK(install_self("/tmp/dac/prog", 0700) == 0 && install_self("/tmp/dac/anyprog", 0755) == 0);
    CHECK(mkdir("/tmp/dac/sticky", 01777) == 0 && chmod("/tmp/dac/sticky", 01777) == 0 && put("/tmp/dac/sticky/roots", "r") == 0);
    /* Root looks into the closed directory first, so the engine knows it. */
    CHECK(stat("/tmp/dac/closed/inside", &st) == 0);
    pid_t pid = fork();
    if (pid == 0) {
        char text[16];
        int bad = 0;
        struct timespec times[2] = {{1, 0}, {1, 0}};
        if (setgid(1000) || setuid(1000)) _exit(90);
        bad += open("/tmp/dac/secret", O_RDONLY) != -1 || errno != EACCES;
        bad += (slurp("/tmp/dac/public", text, sizeof text) != 1) << 1;
        bad += (open("/tmp/dac/public", O_WRONLY) != -1 || errno != EACCES) << 2;
        bad += (slurp("/tmp/dac/group", text, sizeof text) != 1) << 3;
        bad += (put("/tmp/dac/open", "x") != 0) << 4;
        bad += (open("/tmp/dac/new", O_CREAT | O_WRONLY, 0644) != -1 || errno != EACCES) << 5;
        bad += (mkdir("/tmp/dac/d", 0755) != -1 || errno != EACCES) << 6;
        bad += (unlink("/tmp/dac/public") != -1 || errno != EACCES) << 7;
        bad += (stat("/tmp/dac/closed/inside", &st) != -1 || errno != EACCES) << 8;
        bad += (chdir("/tmp/dac/closed") != -1 || errno != EACCES) << 9;
        bad += (access("/tmp/dac/secret", R_OK) != -1 || errno != EACCES || access("/tmp/dac/secret", F_OK) != 0) << 10;
        bad += (access("/tmp/dac/public", R_OK) != 0 || access("/tmp/dac/public", W_OK) != -1) << 11;
        bad += (put("/tmp/dac/sticky/mine", "m") != 0 || unlink("/tmp/dac/sticky/mine") != 0) << 12;
        bad += (unlink("/tmp/dac/sticky/roots") != -1 || errno != EPERM) << 13;
        bad += (utimensat(AT_FDCWD, "/tmp/dac/public", 0, 0) != -1 || errno != EACCES) << 14;
        bad += (utimensat(AT_FDCWD, "/tmp/dac/open", 0, 0) != 0) << 15;
        bad += (utimensat(AT_FDCWD, "/tmp/dac/open", times, 0) != -1 || errno != EPERM) << 16;
        bad += (setxattr("/tmp/dac/public", "user.t", "v", 1, 0) != -1 || errno != EACCES) << 17;
        bad += (getxattr("/tmp/dac/secret", "user.t", text, sizeof text) != -1 || errno != EACCES) << 18;
        bad += (truncate("/tmp/dac/public", 0) != -1 || errno != EACCES) << 19;
        bad += (rename("/tmp/dac/public", "/tmp/dac/sticky/p") != -1 || errno != EACCES) << 20;
        /* What cannot carry an owner record keeps host semantics: the
         * user's own FIFO opens (make's jobserver does this). */
        int fifo = -1;
        bad += (mkfifo("/tmp/dac/sticky/fifo", 0600) != 0 || (fifo = open("/tmp/dac/sticky/fifo", O_RDWR)) < 0 || close(fifo) || unlink("/tmp/dac/sticky/fifo")) << 21;
        if (bad) _exit(bad & 0x3f ? bad & 0x3f : 64 + __builtin_ctz(bad));
        /* Executing takes the class's execute bit. */
        execl("/tmp/dac/prog", "prog", "exit", "91", (char *)0);
        if (errno != EACCES) _exit(92);
        execl("/tmp/dac/anyprog", "anyprog", "exit", "0", (char *)0);
        _exit(93);
    }
    int status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    if (!WIFEXITED(status) || WEXITSTATUS(status)) printf("  permissions child status %d\n", WEXITSTATUS(status));
    /* access(2) asks with the real ids, unless AT_EACCESS. */
    pid = fork();
    if (pid == 0) {
        if (setresuid(1000, 0, 0)) _exit(90);
        int bad = access("/tmp/dac/secret", R_OK) != -1 || errno != EACCES;
        bad += (faccessat(AT_FDCWD, "/tmp/dac/secret", R_OK, AT_EACCESS) != 0) << 1;
        bad += (slurp("/tmp/dac/secret", (char[8]){0}, 8) != 1) << 2;
        _exit(bad);
    }
    status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    CHECK(unlink("/tmp/dac/sticky/roots") == 0 && rmdir("/tmp/dac/sticky") == 0);
    CHECK(unlink("/tmp/dac/closed/inside") == 0 && rmdir("/tmp/dac/closed") == 0);
    for (const char *name = "secret\0public\0group\0open\0prog\0anyprog\0"; *name; name += strlen(name) + 1) {
        char path[64];
        snprintf(path, sizeof path, "/tmp/dac/%s", name);
        CHECK(unlink(path) == 0);
    }
    CHECK(rmdir("/tmp/dac") == 0);
}

static void ownership(void) {
    struct stat st;
    char list[256];
    CHECK(mkdir("/tmp/own", 0755) == 0 && chdir("/tmp/own") == 0);
    CHECK(put("f", "x") == 0 && chmod("f", 0644) == 0);
    CHECK(owned("f", 0, 0, 0644));

    /* Owner and group survive, in this process and another. */
    CHECK(chown("f", 1000, 100) == 0 && owned("f", 1000, 100, 0644));
    int fd = open("f", O_RDONLY);
    CHECK(fd >= 0 && fstat(fd, &st) == 0 && st.st_uid == 1000 && st.st_gid == 100);
    close(fd);
    struct statx sx;
    CHECK(statx(AT_FDCWD, "f", 0, STATX_BASIC_STATS, &sx) == 0 && sx.stx_uid == 1000 && sx.stx_gid == 100 && (sx.stx_mode & 07777) == 0644);
    pid_t pid = fork();
    if (pid == 0) _exit(!owned("/tmp/own/f", 1000, 100, 0644));
    int status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    CHECK(chown("f", -1, 7) == 0 && owned("f", 1000, 7, 0644));

    /* Exact modes, including ones the host cannot hold for its user. */
    CHECK(chmod("f", 0) == 0 && owned("f", 1000, 7, 0));
    CHECK(chmod("f", 01000) == 0 && owned("f", 1000, 7, 01000) && holds("f", "x"));
    CHECK(chmod("f", 0640) == 0 && chown("f", 0, 0) == 0 && owned("f", 0, 0, 0640));
    CHECK(mkdir("closed", 0) == 0 && owned("closed", 0, 0, 0));
    CHECK(put("closed/in", "y") == 0 && holds("closed/in", "y"));
    CHECK(chmod("closed", 0750) == 0 && owned("closed", 0, 0, 0750));
    CHECK(unlink("closed/in") == 0 && rmdir("closed") == 0);
    CHECK(mkdir("sticky", 01777) == 0 && chmod("sticky", 01777) == 0 && owned("sticky", 0, 0, 01777));
    CHECK(chown("sticky", 5, 5) == 0 && owned("sticky", 5, 5, 01777) && rmdir("sticky") == 0);

    /* dpkg's order: create with mode 0, chown and chmod on the descriptor. */
    fd = open("pkg.new", O_CREAT | O_WRONLY | O_TRUNC, 0);
    CHECK(fd >= 0 && fchown(fd, 0, 42) == 0 && fchmod(fd, 02755) == 0 && close(fd) == 0);
    CHECK(rename("pkg.new", "pkg") == 0 && owned("pkg", 0, 42, 02755) && unlink("pkg") == 0);

    /* chown clears set-user-ID, like the kernel does for everyone. */
    CHECK(chmod("f", 04755) == 0 && owned("f", 0, 0, 04755));
    CHECK(chown("f", 2, 2) == 0 && owned("f", 2, 2, 0755));

    /* The record follows the file through rename and hard links. */
    CHECK(rename("f", "g") == 0 && owned("g", 2, 2, 0755));
    CHECK(link("g", "h") == 0 && owned("h", 2, 2, 0755) && chown("h", 3, 3) == 0 && owned("g", 3, 3, 0755));
    CHECK(unlink("h") == 0);

    /* It cannot be seen or touched through extended attributes. */
    ssize_t len = listxattr("g", list, sizeof list);
    int found = 0;
    for (ssize_t at = 0; at < len; at += strlen(list + at) + 1) found |= !strncmp(list + at, "user.ue2", 8);
    CHECK(len >= 0 && !found);
    FAILS(getxattr("g", "user.ue2.m", list, sizeof list), ENODATA);
    FAILS(setxattr("g", "user.ue2.m", "x", 1, 0), EPERM);
    FAILS(removexattr("g", "user.ue2.m"), EPERM);
    CHECK(setxattr("g", "user.other", "v", 1, 0) == 0 && getxattr("g", "user.other", list, sizeof list) == 1);

    /* Device nodes, with the umask applied as by the kernel. */
    mode_t old_mask = umask(022);
    CHECK(mknod("null2", S_IFCHR | 0666, makedev(1, 3)) == 0);
    CHECK(lstat("null2", &st) == 0 && S_ISCHR(st.st_mode) && major(st.st_rdev) == 1 && minor(st.st_rdev) == 3 && (st.st_mode & 0777) == 0644);
    CHECK(statx(AT_FDCWD, "null2", 0, STATX_BASIC_STATS, &sx) == 0 && S_ISCHR(sx.stx_mode) && sx.stx_rdev_major == 1 && sx.stx_rdev_minor == 3);
    CHECK(mknod("blk", S_IFBLK | 0600, makedev(8, 17)) == 0 && lstat("blk", &st) == 0 && S_ISBLK(st.st_mode) && minor(st.st_rdev) == 17);
    CHECK(mkfifo("pipe", 0600) == 0 && lstat("pipe", &st) == 0 && S_ISFIFO(st.st_mode));
    CHECK(unlink("null2") == 0 && unlink("blk") == 0 && unlink("pipe") == 0);
    umask(old_mask);

    /* An ordinary user owns what it creates and is refused what root may do. */
    CHECK(mkdir("home", 0755) == 0 && chown("home", 1000, 1000) == 0);
    pid = fork();
    if (pid == 0) {
        int bad = 0;
        bad += setgid(1000) != 0 || setuid(1000) != 0;
        umask(022);
        bad += put("/tmp/own/home/mine", "m") != 0;
        bad += !owned("/tmp/own/home/mine", 1000, 1000, 0644);
        bad += mkdir("/tmp/own/home/d", 0700) != 0 || !owned("/tmp/own/home/d", 1000, 1000, 0700);
        bad += chmod("/tmp/own/home/mine", 0600) != 0 || !owned("/tmp/own/home/mine", 1000, 1000, 0600);
        bad += chown("/tmp/own/home/mine", 0, -1) != -1 || errno != EPERM;
        bad += chmod("/tmp/own/g", 0777) != -1 || errno != EPERM;
        bad += mknod("/tmp/own/home/dev", S_IFCHR | 0600, makedev(1, 3)) != -1 || errno != EPERM;
        _exit(bad);
    }
    status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    CHECK(unlink("home/mine") == 0 && rmdir("home/d") == 0 && rmdir("home") == 0);

    CHECK(unlink("g") == 0 && chdir("/") == 0 && rmdir("/tmp/own") == 0);
    permissions();
}

/* What `signals` expects an exec'd child to observe. */
static int inherited(void) {
    struct sigaction action;
    sigset_t current;
    int bad = 0;
    bad += sigaction(SIGUSR1, 0, &action) != 0 || action.sa_handler != SIG_IGN;
    bad += sigaction(SIGALRM, 0, &action) != 0 || action.sa_handler != SIG_DFL;
    bad += sigprocmask(SIG_BLOCK, 0, &current) != 0 || !sigismember(&current, SIGUSR2) || sigismember(&current, SIGUSR1);
    return bad;
}

/* --- UNIX sockets ---------------------------------------------------------- */
static void sockets(void) {
    struct sockaddr_un addr = {.sun_family = AF_UNIX};
    strcpy(addr.sun_path, "/tmp/ue2.sock");
    unlink(addr.sun_path);
    int server = socket(AF_UNIX, SOCK_STREAM, 0);
    CHECK(server >= 0 && bind(server, (struct sockaddr *)&addr, sizeof addr) == 0 && listen(server, 1) == 0);
    struct stat st;
    CHECK(stat("/tmp/ue2.sock", &st) == 0 && S_ISSOCK(st.st_mode));
    pid_t pid = fork();
    if (pid == 0) {
        int client = socket(AF_UNIX, SOCK_STREAM, 0);
        if (connect(client, (struct sockaddr *)&addr, sizeof addr) != 0) _exit(1);
        _exit(write(client, "ping", 4) == 4 ? 0 : 2);
    }
    int peer = accept(server, 0, 0);
    char text[8] = {0};
    CHECK(peer >= 0 && read(peer, text, 4) == 4 && !strcmp(text, "ping"));
    int status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    close(peer);
    close(server);
    CHECK(unlink("/tmp/ue2.sock") == 0);

    /* A guest path that fits a socket address while its host path does not. */
    char deep[108] = "/tmp/socket-directory-with-a-rather-long-name";
    CHECK(mkdir(deep, 0700) == 0);
    strcat(deep, "/and-another-level-of-it-for-length");
    CHECK(mkdir(deep, 0700) == 0);
    strcat(deep, "/s.sock");
    CHECK(strlen(deep) < sizeof addr.sun_path);
    strcpy(addr.sun_path, deep);
    server = socket(AF_UNIX, SOCK_STREAM, 0);
    CHECK(server >= 0 && bind(server, (struct sockaddr *)&addr, sizeof addr) == 0 && listen(server, 1) == 0);
    CHECK(stat(deep, &st) == 0 && S_ISSOCK(st.st_mode));
    int client = socket(AF_UNIX, SOCK_STREAM, 0);
    CHECK(client >= 0 && connect(client, (struct sockaddr *)&addr, sizeof addr) == 0);
    peer = accept(server, 0, 0);
    CHECK(peer >= 0 && write(client, "pong", 4) == 4 && read(peer, text, 4) == 4 && !memcmp(text, "pong", 4));
    close(client);
    close(peer);
    close(server);
    CHECK(unlink(deep) == 0);
    *strrchr(deep, '/') = 0;
    CHECK(rmdir(deep) == 0);
    *strrchr(deep, '/') = 0;
    CHECK(rmdir(deep) == 0);

    /* The abstract name space has no path to translate. */
    struct sockaddr_un abstract = {.sun_family = AF_UNIX};
    memcpy(abstract.sun_path, "\0ue2-test", 9);
    int a = socket(AF_UNIX, SOCK_DGRAM, 0);
    CHECK(a >= 0 && bind(a, (struct sockaddr *)&abstract, sizeof(sa_family_t) + 9) == 0);
    close(a);
}

/* --- memory ---------------------------------------------------------------- */
static void memory(void) {
    int fd = open("/etc/target", O_RDONLY);
    char *file = mmap(0, 4096, PROT_READ, MAP_PRIVATE, fd, 0);
    CHECK(file != MAP_FAILED && !memcmp(file, "inside\n", 7));
    close(fd);
    char *fixed = mmap(file, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
    CHECK(fixed == file && fixed[0] == 0);
    munmap(fixed, 4096);
    void *heap = malloc(8 << 20);
    CHECK(heap && memset(heap, 1, 8 << 20));
    free(heap);
    CHECK(sbrk(0) != (void *)-1);
}

static int prctl_seccomp(void) {
    return prctl(PR_SET_SECCOMP, 1 /* strict */, 0, 0, 0);
}

static int put(const char *path, const char *text) {
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0644);
    if (fd < 0) return -1;
    ssize_t done = write(fd, text, strlen(text));
    close(fd);
    return done == (ssize_t)strlen(text) ? 0 : -1;
}

static int holds(const char *path, const char *text) {
    char got[64];
    return slurp(path, got, sizeof got) >= 0 && !strcmp(got, text);
}

/* --- names keep their meaning when the name space changes ------------------ */
static void names(void) {
    struct stat a, b;

    /* A mount point is the mounted directory by whatever route it is named. */
    CHECK(stat("/usr", &a) == 0 && chdir("/") == 0);
    CHECK(stat("usr", &b) == 0 && a.st_ino == b.st_ino && a.st_dev == b.st_dev);
    CHECK(lstat("usr", &b) == 0 && a.st_ino == b.st_ino && a.st_dev == b.st_dev);
    CHECK(stat("usr/bin", &b) == 0 && stat("/usr/bin", &a) == 0 && a.st_ino == b.st_ino);
    CHECK(stat("/usr", &a) == 0);
    int root = open("/", O_RDONLY | O_DIRECTORY);
    CHECK(root >= 0 && fstatat(root, "usr", &b, 0) == 0 && a.st_ino == b.st_ino && a.st_dev == b.st_dev);
    int fd = openat(root, "usr", O_RDONLY | O_DIRECTORY);
    CHECK(fd >= 0 && fstat(fd, &b) == 0 && a.st_ino == b.st_ino && a.st_dev == b.st_dev);
    close(fd);
    fd = open("usr", O_RDONLY | O_DIRECTORY);
    CHECK(fd >= 0 && fstat(fd, &b) == 0 && a.st_ino == b.st_ino && a.st_dev == b.st_dev);
    close(fd);
    close(root);

    /* A path through a linked directory follows the link as it is now. */
    CHECK(mkdir("/tmp/n", 0755) == 0 && mkdir("/tmp/n/one", 0755) == 0 && mkdir("/tmp/n/two", 0755) == 0);
    CHECK(put("/tmp/n/one/f", "one") == 0 && put("/tmp/n/two/f", "two") == 0);
    CHECK(symlink("one", "/tmp/n/cur") == 0);
    CHECK(holds("/tmp/n/cur/f", "one") && holds("/tmp/n/cur/f", "one"));
    CHECK(unlink("/tmp/n/cur") == 0 && symlink("two", "/tmp/n/cur") == 0);
    CHECK(holds("/tmp/n/cur/f", "two"));
    CHECK(symlink("one", "/tmp/n/next") == 0 && rename("/tmp/n/next", "/tmp/n/cur") == 0);
    CHECK(holds("/tmp/n/cur/f", "one"));
    CHECK(stat("/tmp/n/cur/f", &a) == 0 && stat("/tmp/n/one/f", &b) == 0 && a.st_ino == b.st_ino);

    /* Another process that has used a directory sees it renamed away. */
    int to_child[2], to_parent[2];
    char byte = 0;
    CHECK(pipe(to_child) == 0 && pipe(to_parent) == 0);
    pid_t pid = fork();
    if (pid == 0) {
        int bad = !holds("/tmp/n/one/f", "one");
        bad += write(to_parent[1], "r", 1) != 1;
        bad += read(to_child[0], &byte, 1) != 1;
        bad += holds("/tmp/n/one/f", "one") || errno != ENOENT;
        bad += !holds("/tmp/n/moved/f", "one");
        bad += !holds("/tmp/n/cur/f", "two");
        _exit(bad);
    }
    CHECK(read(to_parent[0], &byte, 1) == 1);
    CHECK(rename("/tmp/n/one", "/tmp/n/moved") == 0);
    CHECK(unlink("/tmp/n/cur") == 0 && symlink("two", "/tmp/n/cur") == 0);
    CHECK(write(to_child[1], "g", 1) == 1);
    int status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);

    /* A directory removed and made again is the new one. */
    CHECK(unlink("/tmp/n/two/f") == 0 && unlink("/tmp/n/cur") == 0 && rmdir("/tmp/n/two") == 0);
    FAILS(stat("/tmp/n/two/f", &a), ENOENT);
    CHECK(mkdir("/tmp/n/two", 0755) == 0 && put("/tmp/n/two/f", "new") == 0 && holds("/tmp/n/two/f", "new"));
    CHECK(unlink("/tmp/n/two/f") == 0 && rmdir("/tmp/n/two") == 0);
    CHECK(unlink("/tmp/n/moved/f") == 0 && rmdir("/tmp/n/moved") == 0 && rmdir("/tmp/n") == 0);
}

/* --- guest: host system calls per guest call ------------------------------- */
static void counters(unsigned long out[2]) {
    if (prctl(0x55453200, out, 0, 0, 0) != 0) out[0] = out[1] = ~0UL;
}

/* Runs `statement` once to warm up, then `ROUNDS` times, and requires that
 * each round trapped `traps` times and made exactly `host` host calls. */
#define ROUNDS 16
#define COSTS(traps, host, statement) \
    do { \
        unsigned long before_[2], after_[2]; \
        statement; \
        counters(before_); \
        for (int round_ = 0; round_ < ROUNDS; round_++) { statement; } \
        counters(after_); \
        long traps_ = (long)(after_[0] - before_[0]) - 1, host_ = (long)(after_[1] - before_[1]); \
        if (traps_ != ROUNDS * (traps) || host_ != ROUNDS * (host)) { \
            failures++; \
            printf("  FAIL %s:%d: %s: %.2f traps and %.2f host calls per round, want %d and %d\n", __FILE__, __LINE__, \
                   #statement, (double)traps_ / ROUNDS, (double)host_ / ROUNDS, traps, host); \
        } \
    } while (0)

static void budget(void) {
    struct stat st;
    char text[64];
    int fd, dir;
    CHECK(mkdir("/tmp/b", 0755) == 0 && put("/tmp/b/f", "x") == 0 && chdir("/tmp/b") == 0);
    dir = open("/tmp/b", O_RDONLY | O_DIRECTORY);
    fd = open("/tmp/b/f", O_RDONLY);
    CHECK(dir >= 0 && fd >= 0);

    /* Calls the kernel takes directly never reach the engine. */
    COSTS(0, 0, getppid());
    COSTS(0, 0, pread(fd, text, 1, 0));
    COSTS(0, 0, lseek(fd, 0, SEEK_SET));
    /* Answered from engine state. */
    COSTS(1, 0, getuid());
    COSTS(1, 0, sigprocmask(SIG_BLOCK, 0, 0));
    /* One host call for one guest call. */
    COSTS(1, 1, fstat(fd, &st));
    COSTS(1, 1, stat("/tmp/b/f", &st));
    COSTS(1, 1, lstat("/tmp/b/f", &st));
    COSTS(1, 1, stat("f", &st));
    COSTS(1, 1, stat("/tmp/b/missing", &st));
    COSTS(1, 1, stat("/usr/lib/aarch64-linux-gnu/libc.so.6", &st));
    COSTS(1, 1, access("/tmp/b/f", F_OK));
    COSTS(1, 1, readlink("/links/absolute", text, sizeof text));
    COSTS(1, 1, getcwd(text, sizeof text));
    /* An open that could block lets guest signals in around the call. */
    COSTS(1, 3, close(open("/tmp/b/f", O_RDONLY)));
    COSTS(1, 3, close(open("f", O_RDONLY)));
    COSTS(1, 1, close(open("/tmp/b", O_RDONLY | O_DIRECTORY)));
    COSTS(1, 1, close(open("/tmp/b/f", O_RDONLY | O_NONBLOCK)));
    COSTS(2, 2, (mkdir("/tmp/b/d", 0755), rmdir("/tmp/b/d")));
    /* Documented extras: a link must be ruled out, or a type is needed. */
    COSTS(1, 2, access("/tmp/b/f", R_OK));
    COSTS(1, 2, fstatat(dir, "f", &st, 0));
    COSTS(2, 5, (close(open("/tmp/b/g", O_WRONLY | O_CREAT, 0644)), unlink("/tmp/b/g")));
    COSTS(2, 3, (close(open("/tmp/b/g", O_WRONLY | O_CREAT | O_EXCL, 0644)), unlink("/tmp/b/g")));
    COSTS(2, 6, (rename("/tmp/b/f", "/tmp/b/h"), rename("/tmp/b/h", "/tmp/b/f")));

    close(fd);
    close(dir);
    CHECK(chdir("/") == 0 && unlink("/tmp/b/f") == 0 && rmdir("/tmp/b") == 0);
}

/* The vestibule address is refused to fixed mappings (guest only). */
static void vestibule(void) {
    void *at = (void *)0x3000000000UL;
    FAILS(mmap(at, 4096, PROT_READ, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0) == MAP_FAILED ? -1 : 0, ENOMEM);
    FAILS(prctl_seccomp(), EINVAL);
}

int main(int argc, char **argv) {
    self = argv[0];
    const char *group = argc > 1 ? argv[1] : "";
    setvbuf(stdout, 0, _IOLBF, 0);
    if (!strcmp(group, "exit")) return atoi(argv[2]);
    if (!strcmp(group, "whoami")) return !(getuid() == (uid_t)atoi(argv[2]) && geteuid() == (uid_t)atoi(argv[2]));
    if (!strcmp(group, "ids")) {
        /* real uid, effective uid, effective gid, AT_SECURE, no_new_privs */
        if (getuid() != (uid_t)atoi(argv[2]) || geteuid() != (uid_t)atoi(argv[3]) || getegid() != (gid_t)atoi(argv[4])) return 1;
        if (getauxval(AT_SECURE) != (unsigned long)atoi(argv[5])) return 2;
        if (prctl(PR_GET_NO_NEW_PRIVS, 0, 0, 0, 0) != atoi(argv[6])) return 3;
        if (status_no_new_privs("/proc/self/status") != atoi(argv[6])) return 5;
        /* The saved id follows: a set-user-ID root program may become root. */
        if (geteuid() == 0 && getuid() != 0 && (setuid(0) != 0 || getuid() != 0)) return 4;
        return 0;
    }
    if (!strcmp(group, "caps")) {
        /* real and effective uid, effective capabilities (hex), AT_SECURE */
        if (getuid() != (uid_t)atoi(argv[2]) || geteuid() != (uid_t)atoi(argv[2])) return 1;
        if (cap_effective() != (unsigned)strtoul(argv[3], 0, 16)) return 2;
        return getauxval(AT_SECURE) != (unsigned long)atoi(argv[4]) ? 3 : 0;
    }
    if (!strcmp(group, "same-ids")) return !(getuid() == geteuid() && getgid() == getegid() && !getauxval(AT_SECURE));
    if (!strcmp(group, "inherited")) return inherited();
    if (!strcmp(group, "nofile")) {
        struct rlimit limit;
        return !(getrlimit(RLIMIT_NOFILE, &limit) == 0 && limit.rlim_cur == (rlim_t)atoi(argv[2]));
    }
    if (!strcmp(group, "comm") || (argc == 2 && !strcmp(argv[1], "/t/script-comm"))) {
        char name[32] = "";
        slurp("/proc/self/comm", name, sizeof name);
        fputs(name, stdout);
        return 0;
    }
    if (!strcmp(group, "env")) {
        puts(getenv(argv[2]) ? getenv(argv[2]) : "(unset)");
        return 0;
    }
    if (!strcmp(group, "args") || argc == 1 || argv[1][0] == '/' || !strcmp(argv[1], "fixed arg")) {
        /* Also the interpreter of the test scripts: print what arrived. */
        printf("[args]");
        for (int i = !strcmp(group, "args") ? 2 : 1; i < argc; i++) printf("[%s]", argv[i]);
        printf("\n");
        return 0;
    }
    if (!strcmp(group, "paths")) paths();
    else if (!strcmp(group, "files")) files();
    else if (!strcmp(group, "procfs")) procfs();
    else if (!strcmp(group, "identity")) identity();
    else if (!strcmp(group, "descriptors")) descriptors();
    else if (!strcmp(group, "processes")) processes();
    else if (!strcmp(group, "exec")) exec();
    else if (!strcmp(group, "signals")) signals();
    else if (!strcmp(group, "sockets")) sockets();
    else if (!strcmp(group, "memory")) memory();
    else if (!strcmp(group, "vestibule")) vestibule();
    else if (!strcmp(group, "names")) names();
    else if (!strcmp(group, "interrupts")) interrupts();
    else if (!strcmp(group, "hardlinks")) hardlinks();
    else if (!strcmp(group, "ownership")) ownership();
    else if (!strcmp(group, "budget")) budget();
    else {
        printf("unknown group %s\n", group);
        return 100;
    }
    return failures > 99 ? 99 : failures;
}
