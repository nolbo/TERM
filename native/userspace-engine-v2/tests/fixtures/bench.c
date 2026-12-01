/* Micro-benchmarks of the paths the engine cares about. Prints one line per
 * operation: name and nanoseconds per call (best of three runs). */
#define _GNU_SOURCE
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static const char *self;
static int zero;

static double now(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1e9 + ts.tv_nsec;
}

static void op_getppid(void) { syscall(SYS_getppid); }
static void op_read(void) { char byte; if (read(zero, &byte, 1) != 1) abort(); }
static void op_fstat(void) { struct stat st; if (fstat(zero, &st)) abort(); }
static void op_stat_short(void) { struct stat st; if (stat("/etc/target", &st)) abort(); }
static void op_stat_deep(void) { struct stat st; if (stat("/usr/lib/aarch64-linux-gnu/libc.so.6", &st)) abort(); }
static void op_stat_relative(void) { struct stat st; if (stat("target", &st)) abort(); }
static void op_stat_missing(void) { struct stat st; stat("/etc/missing-file", &st); }
static void op_lstat_link(void) { struct stat st; if (lstat("/links/absolute", &st)) abort(); }
static void op_stat_link(void) { struct stat st; if (stat("/links/absolute", &st)) abort(); }
static void op_open_close(void) { int fd = open("/etc/target", O_RDONLY); if (fd < 0) abort(); close(fd); }
static void op_access(void) { if (access("/etc/target", R_OK)) abort(); }
static void op_fork(void) {
    pid_t pid = fork();
    if (pid == 0) _exit(0);
    waitpid(pid, 0, 0);
}
static void op_spawn(void) {
    pid_t pid = vfork();
    if (pid == 0) {
        execl(self, self, "exit", (char *)0);
        _exit(127);
    }
    waitpid(pid, 0, 0);
}

static void bench(const char *name, void (*op)(void), long count) {
    double best = 1e18;
    for (int round = 0; round < 3; round++) {
        double start = now();
        for (long i = 0; i < count; i++) op();
        double each = (now() - start) / count;
        if (each < best) best = each;
    }
    printf("%-16s %10.0f\n", name, best);
}

int main(int argc, char **argv) {
    self = argv[0];
    if (argc > 1 && !strcmp(argv[1], "exit")) return 0;
    long scale = argc > 1 ? atol(argv[1]) : 1;
    zero = open("/dev/zero", O_RDONLY);
    if (zero < 0 || chdir("/etc")) return 1;
    bench("getppid", op_getppid, 200000 * scale);
    bench("read", op_read, 200000 * scale);
    bench("fstat", op_fstat, 100000 * scale);
    bench("stat-short", op_stat_short, 50000 * scale);
    bench("stat-deep", op_stat_deep, 50000 * scale);
    bench("stat-relative", op_stat_relative, 50000 * scale);
    bench("stat-missing", op_stat_missing, 50000 * scale);
    bench("lstat-link", op_lstat_link, 50000 * scale);
    bench("stat-link", op_stat_link, 50000 * scale);
    bench("access", op_access, 50000 * scale);
    bench("open-close", op_open_close, 50000 * scale);
    bench("fork-wait", op_fork, 300 * scale);
    bench("vfork-exec-wait", op_spawn, 300 * scale);
    return 0;
}
