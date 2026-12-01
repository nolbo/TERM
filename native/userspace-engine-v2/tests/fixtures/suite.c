/* Behaviour checks run as a guest program. Each group is selected by name;
 * the exit status is the number of failed checks. Groups marked "guest"
 * assert the guest view of the test root and are meaningless natively. */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <signal.h>
#include <spawn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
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
    uid_t r, e, s;
    gid_t groups[8];
    CHECK(getuid() == 0 && geteuid() == 0 && getgid() == 0 && getegid() == 0);
    CHECK(stat(self, &st) == 0 && st.st_uid == 0 && st.st_gid == 0);
    CHECK(getgroups(8, groups) == 1 && groups[0] == 0);
    CHECK(chown("/etc/target", 12, 34) == 0);
    FAILS(chown("/etc/missing", 12, 34), ENOENT);
    pid_t pid = fork();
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
    int status = wait_status(pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    CHECK(getuid() == 0);
}

/* --- guest: the engine's descriptors are out of reach -------------------- */
static void descriptors(void) {
    struct rlimit limit, low = {64, 64}, back;
    for (int fd = 1000; fd <= 1023; fd++) {
        FAILS(close(fd), EBADF);
        FAILS(fcntl(fd, F_SETFD, FD_CLOEXEC), EBADF);
        FAILS(dup2(1, fd), EBADF);
    }
    /* Descriptors flow around the island instead of into it. */
    int above = fcntl(1, F_DUPFD, 1000);
    CHECK(above >= 1024 && close(above) == 0);
    CHECK(dup2(1, 999) == 999 && close(999) == 0);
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
    if (!strcmp(group, "inherited")) return inherited();
    if (!strcmp(group, "nofile")) {
        struct rlimit limit;
        return !(getrlimit(RLIMIT_NOFILE, &limit) == 0 && limit.rlim_cur == (rlim_t)atoi(argv[2]));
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
    else {
        printf("unknown group %s\n", group);
        return 100;
    }
    return failures > 99 ? 99 : failures;
}
