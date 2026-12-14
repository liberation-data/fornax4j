// fornax-av-sandbox: starts fornax-av's worker JVM confined by Landlock and a system-call filter from its first
// instruction (#894). Apache-2.0. Linux only (x86_64 and aarch64). Built by native/ffmpeg/build.sh beside libfornax_av,
// and shipped with it in the ffmpeg natives jar.
//
//   fornax-av-sandbox --abi
//       prints the Landlock ABI this kernel offers: 1 and up, 0 when Landlock is built in but off, -1 when there is none
//   fornax-av-sandbox [--connect SOCKET] [--read PATH]... --write DIR [--exec FILE]... -- PROGRAM [ARG]...
//       confines itself, then runs PROGRAM (which must be one of the --exec files) with ARGs, in its own place (execve:
//       the same process, its pipes and its environment, as it was given them)
//
// A JVM can't confine itself with Landlock: landlock_restrict_self() confines the thread that calls it (and threads it
// starts later), and a JVM has dozens running by then. Confining every thread at once (LANDLOCK_RESTRICT_SELF_TSYNC) is
// in few kernels. This program is single-threaded: it confines itself, and Landlock, no_new_privs and the system-call
// filter carry across execve, so every thread the JVM ever has is confined from its first instruction.
//
//   --connect SOCKET  before anything is confined, connect to the Unix socket SOCKET (a path) and make the connection
//                     the program's standard input: the worker's channel to its parent, already open, so the worker
//                     never opens one itself. /dev/null may then be opened to read and write too (Java's
//                     System.inheritedChannel() opens it for when the channel closes).
//
// The Landlock rule set, for every right the kernel's Landlock ABI knows (ABI 4 at least, or it refuses: exit 3):
//   --read PATH   read files, and list folders, beneath PATH (a file or a folder); a PATH that isn't there is skipped
//   --write DIR   read, write, make, truncate and remove files beneath DIR: the worker's shared-memory folder. One only.
//                 It must be a folder (not a link to one), owned by this user, with mode 0700, or this refuses (exit 4)
//   --exec FILE   read and run FILE (a regular file); nothing else may be run. The JVM and the kernel need java itself
//                 and its ELF interpreter (the dynamic loader); loading libraries maps them, which isn't running them
// and no TCP bind or connect (ABI 4), no UDP bind, connect or send (ABI 10), no abstract Unix sockets or signals
// outside the domain (ABI 6), no Unix sockets by path (ABI 9). Everything else the file system rights cover is denied
// everywhere. Landlock also keeps the program from tracing or reading the memory of any process outside it (ptrace,
// process_vm_readv and the like), on every ABI.
//
// The system-call filter (seccomp), the same on every ABI: the calls below fail with EPERM, never a signal, so code in
// the JVM that tries one goes on without it.
//   socket (and socketcall, where there is one)               always: no socket of any kind is made, network or local
//   socketpair                                                but for pairs of connected Unix stream sockets: they
//                                                             reach nothing but each other, and Java's NIO makes one as
//                                                             it starts (sun.nio.ch.UnixDispatcher, for closing channels)
//   io_uring_setup, io_uring_enter, io_uring_register         always: io_uring can make and connect sockets by itself
//   kill, tkill, tgkill, rt_sigqueueinfo, rt_tgsigqueueinfo   unless the target (pid, tid or tgid) is this process
//   pidfd_send_signal                                         always (a pidfd's process can't be told in a filter)
//   fcntl F_SETOWN and F_SETOWN_EX, ioctl FIOSETOWN and SIOCSPGRP   always: they would have the kernel signal another
//                                                             process (SIGIO) when a file is ready
// and any call of another ABI than the program's own (i386 on x86_64, x32's) fails with EPERM too.
//
// Exit codes, when PROGRAM isn't run: 2 usage, 3 Landlock can't confine here (below ABI 4, or off), 4 the --write folder
// isn't private, 5 the system-call filter couldn't be set, 6 SOCKET couldn't be connected, 1 anything else. Each says
// why on standard error, one line starting "fornax-av-sandbox: ".
//
// Built with -DFORNAX_AV_TEST (the test copy, never in a jar), it takes two options more, for fornax-av's tests:
//   --test-landlock-abi N   use at most Landlock ABI N (to show what the filter does on a kernel with ABI 4)
//   --test-filter off       set no system-call filter (to show what is open without it)
//   --test-filter log       set it, and have the kernel log each call it denies to the audit log (journalctl
//                           _TRANSPORT=audit, type SECCOMP): to find what a JVM tries that the filter denies
//   --test-filter fail      fail as setting it does on a kernel without seccomp filters (EINVAL): exit 5
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <unistd.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <linux/sockios.h>

// Landlock's definitions are here rather than from <linux/landlock.h>: the build machines' kernel headers are older than
// the kernels it runs on, and every right is asked for only where the kernel's ABI says it has it.
#ifndef SYS_landlock_create_ruleset
#define SYS_landlock_create_ruleset 444
#define SYS_landlock_add_rule 445
#define SYS_landlock_restrict_self 446
#endif
#ifndef SYS_close_range
#define SYS_close_range 436
#endif
#define LL_CREATE_RULESET_VERSION (1U << 0)
#define LL_RULE_PATH_BENEATH 1

#define LL_FS_EXECUTE (1ULL << 0)
#define LL_FS_WRITE_FILE (1ULL << 1)
#define LL_FS_READ_FILE (1ULL << 2)
#define LL_FS_READ_DIR (1ULL << 3)
#define LL_FS_REMOVE_FILE (1ULL << 5)
#define LL_FS_MAKE_REG (1ULL << 8)
#define LL_FS_TRUNCATE (1ULL << 14)       // ABI 3
#define LL_FS_IOCTL_DEV (1ULL << 15)      // ABI 5
#define LL_FS_RESOLVE_UNIX (1ULL << 16)   // ABI 9
// what a rule on a file (not a folder) may grant
#define LL_FS_FILE (LL_FS_EXECUTE | LL_FS_WRITE_FILE | LL_FS_READ_FILE | LL_FS_TRUNCATE | LL_FS_IOCTL_DEV)

struct ll_ruleset_attr { uint64_t handled_access_fs, handled_access_net, scoped; };
struct ll_path_beneath { uint64_t allowed_access; int32_t parent_fd; } __attribute__((packed));

// The system-call filter is for the architecture this is built for, whose calls it reads (their numbers, and the low 32
// bits of an argument at the start of its 64: little-endian).
#if defined(__x86_64__)
#define FILTER_ARCH AUDIT_ARCH_X86_64
#elif defined(__aarch64__)
#define FILTER_ARCH AUDIT_ARCH_AARCH64
#else
#error "fornax-av-sandbox's system-call filter is written for x86_64 and aarch64 only"
#endif
#if __BYTE_ORDER__ != __ORDER_LITTLE_ENDIAN__
#error "fornax-av-sandbox's system-call filter reads arguments as little-endian"
#endif
// in every kernel with Landlock ABI 4, but not in every build machine's headers (the same numbers on both architectures)
#ifndef __NR_pidfd_send_signal
#define __NR_pidfd_send_signal 424
#endif
#ifndef __NR_io_uring_setup
#define __NR_io_uring_setup 425
#define __NR_io_uring_enter 426
#define __NR_io_uring_register 427
#endif
#ifndef F_SETOWN_EX
#define F_SETOWN_EX 15
#endif
#define X32_SYSCALL_BIT 0x40000000U

#define MAX_RULES 4096

static int die(int code, const char * fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    fputs("fornax-av-sandbox: ", stderr);
    vfprintf(stderr, fmt, ap);
    fputc('\n', stderr);
    va_end(ap);
    exit(code);
}

static int abi(void) {
    long r = syscall(SYS_landlock_create_ruleset, NULL, 0, LL_CREATE_RULESET_VERSION);
    if (r >= 1) return (int) r;
    return errno == EOPNOTSUPP ? 0 : -1;
}

/** Every file system right the ABI knows: ABI 1 has 13, 2 adds REFER, 3 TRUNCATE, 5 IOCTL_DEV, 9 RESOLVE_UNIX. */
static uint64_t fs_rights(int abi) {
    uint64_t r = (1ULL << 13) - 1;
    if (abi >= 2) r |= 1ULL << 13;
    if (abi >= 3) r |= LL_FS_TRUNCATE;
    if (abi >= 5) r |= LL_FS_IOCTL_DEV;
    if (abi >= 9) r |= LL_FS_RESOLVE_UNIX;
    return r;
}

/** TCP bind and connect from ABI 4; UDP bind, connect and send from 10. */
static uint64_t net_rights(int abi) {
    uint64_t r = 0;
    if (abi >= 4) r |= 3;
    if (abi >= 10) r |= 12;
    return r;
}

/** Abstract Unix sockets and signals outside the domain, from ABI 6. */
static uint64_t scopes(int abi) { return abi >= 6 ? 3 : 0; }

/** Adds a rule for fd, open on path; closes fd. */
static void rule_fd(int ruleset, int fd, const char * path, uint64_t access, uint64_t handled, int want_file) {
    struct stat st;
    if (fstat(fd, &st) != 0) die(1, "could not stat %s: %s", path, strerror(errno));
    if (want_file && !S_ISREG(st.st_mode)) die(2, "%s isn't a regular file", path);
    struct ll_path_beneath r = { access & handled & (S_ISDIR(st.st_mode) ? ~0ULL : LL_FS_FILE), fd };
    if (r.allowed_access && syscall(SYS_landlock_add_rule, ruleset, LL_RULE_PATH_BENEATH, &r, 0) != 0)
        die(1, "could not add a rule for %s: %s", path, strerror(errno));
    close(fd);
}

/** Adds a rule for path; a path that isn't there is skipped when optional. */
static void rule(int ruleset, const char * path, uint64_t access, uint64_t handled, int optional, int want_file) {
    int fd = open(path, O_PATH | O_CLOEXEC);
    if (fd < 0) {
        if (errno == ENOENT && optional) return;   // a class path entry that isn't there, say: nothing to allow
        die(1, "could not open %s for a rule: %s", path, strerror(errno));
    }
    rule_fd(ruleset, fd, path, access, handled, want_file);
}

/**
 * The --write folder: a folder, not a link, this user's, mode 0700. Returns it open, for its rule: the folder checked
 * is the one allowed, even should its path be swapped for another (a link, say) in between.
 */
static int check_private(const char * dir) {
    int fd = open(dir, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) die(4, "the shared-memory folder %s can't be used: %s (it must be a folder, not a link)", dir, strerror(errno));
    struct stat st;
    if (fstat(fd, &st) != 0) die(1, "could not stat %s: %s", dir, strerror(errno));
    if (st.st_uid != geteuid())
        die(4, "the shared-memory folder %s belongs to user %u, not this one (%u)", dir, (unsigned) st.st_uid, (unsigned) geteuid());
    if ((st.st_mode & 07777) != 0700)
        die(4, "the shared-memory folder %s has mode %04o, not 0700", dir, (unsigned) (st.st_mode & 07777));
    return fd;
}

/** Connects to the Unix socket at path, and makes the connection standard input. */
static void connect_stdin(const char * path) {
    struct sockaddr_un a = { .sun_family = AF_UNIX };
    if (strlen(path) >= sizeof a.sun_path) die(2, "--connect %s: too long for a Unix socket's path", path);
    strcpy(a.sun_path, path);
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);   // not close-on-exec: it is the program's, as its standard input
    if (fd < 0) die(6, "could not make a socket to connect to %s: %s", path, strerror(errno));
    if (connect(fd, (struct sockaddr *) &a, sizeof a) != 0) die(6, "could not connect to %s: %s", path, strerror(errno));
    if (fd != 0) {
        if (dup2(fd, 0) != 0) die(6, "could not make the connection to %s standard input: %s", path, strerror(errno));
        close(fd);
    }
}

// ---- the system-call filter ----

// A small assembler for it: jumps name labels, which are worked out once the program is whole (BPF's conditional jumps
// are relative, and forward only: every label is after every jump to it).
enum { L_ALLOW, L_DENY, L_OWN_PROCESS, L_SOCKETPAIR, L_FCNTL, L_IOCTL, N_LABELS };
#define MAX_FILTER 64
struct filter {
    struct sock_filter code[MAX_FILTER];
    int jt[MAX_FILTER], jf[MAX_FILTER];   // a label, or -1: the next instruction
    int at[N_LABELS];
    int n;
};

static void emit(struct filter * f, uint16_t code, uint32_t k, int jt, int jf) {
    if (f->n == MAX_FILTER) die(1, "the system-call filter is too long");
    f->code[f->n] = (struct sock_filter) { code, 0, 0, k };
    f->jt[f->n] = jt;
    f->jf[f->n] = jf;
    f->n++;
}
static void load(struct filter * f, uint32_t offset) { emit(f, BPF_LD | BPF_W | BPF_ABS, offset, -1, -1); }
static void ret(struct filter * f, uint32_t action) { emit(f, BPF_RET | BPF_K, action, -1, -1); }
/** If the accumulator equals k, to label; else on. */
static void if_eq(struct filter * f, uint32_t k, int label) { emit(f, BPF_JMP | BPF_JEQ | BPF_K, k, label, -1); }
static void label(struct filter * f, int l) { f->at[l] = f->n; }

static uint8_t offset_to(struct filter * f, int from, int label) {
    if (label < 0) return 0;
    int d = f->at[label] - (from + 1);
    if (d < 0 || d > 255) die(1, "the system-call filter has a jump it can't make (%d)", d);
    return (uint8_t) d;
}

/** The low 32 bits of argument i (the kernel reads a pid, a command or a request as 32 bits, whatever the rest holds). */
#define ARG_LOW(i) ((uint32_t) (offsetof(struct seccomp_data, args) + 8 * (i)))

/**
 * Sets the filter described at the top: no_new_privs must be set already. Inherited across execve, and by every thread.
 * mode: 1 set it, 2 set it logging what it denies, 3 fail as a kernel without seccomp filters does (the test copy's).
 */
static void filter_syscalls(int mode) {
    struct filter f = { .n = 0 };
    uint32_t self = (uint32_t) getpid();   // the program's pid after execve, as before: the target the signal calls may name

    load(&f, offsetof(struct seccomp_data, arch));
    emit(&f, BPF_JMP | BPF_JEQ | BPF_K, FILTER_ARCH, -1, L_DENY);   // another ABI's calls: their numbers mean other calls
    load(&f, offsetof(struct seccomp_data, nr));
#if defined(__x86_64__)
    emit(&f, BPF_JMP | BPF_JGE | BPF_K, X32_SYSCALL_BIT, L_DENY, -1);   // x32's calls are x86_64's, flagged
#endif
    if_eq(&f, __NR_socket, L_DENY);
    if_eq(&f, __NR_socketpair, L_SOCKETPAIR);
#ifdef __NR_socketcall   // neither x86_64 nor aarch64 has it (i386 does, and its calls are denied above): for completeness
    if_eq(&f, __NR_socketcall, L_DENY);
#endif
    if_eq(&f, __NR_io_uring_setup, L_DENY);
    if_eq(&f, __NR_io_uring_enter, L_DENY);
    if_eq(&f, __NR_io_uring_register, L_DENY);
    if_eq(&f, __NR_pidfd_send_signal, L_DENY);
    if_eq(&f, __NR_kill, L_OWN_PROCESS);
    if_eq(&f, __NR_tkill, L_OWN_PROCESS);
    if_eq(&f, __NR_tgkill, L_OWN_PROCESS);
    if_eq(&f, __NR_rt_sigqueueinfo, L_OWN_PROCESS);
    if_eq(&f, __NR_rt_tgsigqueueinfo, L_OWN_PROCESS);
    if_eq(&f, __NR_fcntl, L_FCNTL);
    if_eq(&f, __NR_ioctl, L_IOCTL);
    ret(&f, SECCOMP_RET_ALLOW);

    // kill(pid), tkill(tid), tgkill(tgid, ...), rt_sigqueueinfo(tgid, ...), rt_tgsigqueueinfo(tgid, ...): only this
    // process (its pid is its own thread group's id, and its first thread's id). Not 0 nor a negative pid: those are
    // process groups, and the worker's is its application's. tgkill(pid, tid) reaches only this process's threads.
    label(&f, L_OWN_PROCESS);
    load(&f, ARG_LOW(0));
    if_eq(&f, self, L_ALLOW);
    ret(&f, SECCOMP_RET_ERRNO | (EPERM & SECCOMP_RET_DATA));

    // socketpair(AF_UNIX, SOCK_STREAM, 0), with or without SOCK_NONBLOCK and SOCK_CLOEXEC: nothing else
    label(&f, L_SOCKETPAIR);
    load(&f, ARG_LOW(0));
    emit(&f, BPF_JMP | BPF_JEQ | BPF_K, AF_UNIX, -1, L_DENY);
    load(&f, ARG_LOW(1));
    emit(&f, BPF_ALU | BPF_AND | BPF_K, ~(uint32_t) (SOCK_NONBLOCK | SOCK_CLOEXEC), -1, -1);
    emit(&f, BPF_JMP | BPF_JEQ | BPF_K, SOCK_STREAM, -1, L_DENY);
    load(&f, ARG_LOW(2));
    if_eq(&f, 0, L_ALLOW);
    ret(&f, SECCOMP_RET_ERRNO | (EPERM & SECCOMP_RET_DATA));

    label(&f, L_FCNTL);
    load(&f, ARG_LOW(1));
    if_eq(&f, F_SETOWN, L_DENY);
    if_eq(&f, F_SETOWN_EX, L_DENY);
    ret(&f, SECCOMP_RET_ALLOW);

    label(&f, L_IOCTL);
    load(&f, ARG_LOW(1));
    if_eq(&f, FIOSETOWN, L_DENY);
    if_eq(&f, SIOCSPGRP, L_DENY);
    ret(&f, SECCOMP_RET_ALLOW);

    label(&f, L_ALLOW);
    ret(&f, SECCOMP_RET_ALLOW);
    label(&f, L_DENY);
    ret(&f, SECCOMP_RET_ERRNO | (EPERM & SECCOMP_RET_DATA));

    for (int i = 0; i < f.n; i++) {
        if (BPF_CLASS(f.code[i].code) != BPF_JMP) continue;
        f.code[i].jt = offset_to(&f, i, f.jt[i]);
        f.code[i].jf = offset_to(&f, i, f.jf[i]);
    }
    struct sock_fprog prog = { (unsigned short) f.n, f.code };
    int failed = mode == 3 ? (errno = EINVAL, 1)
            : mode == 2 ? syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, SECCOMP_FILTER_FLAG_LOG, &prog) != 0
            : prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &prog, 0, 0) != 0;
    if (!failed) return;
    // EINVAL: a kernel built without seccomp filters (or a filter it won't take, which the build's tests would show)
    if (errno == EINVAL)
        die(5, "this kernel doesn't allow a seccomp filter (%s; needs CONFIG_SECCOMP_FILTER, as Linux distributions build it); "
               "the worker can't be confined, so fornax-av won't decode", strerror(errno));
    die(5, "could not set its system-call filter (seccomp): %s; the worker can't be confined, so fornax-av won't decode", strerror(errno));
}

int main(int argc, char ** argv) {
    if (argc == 2 && strcmp(argv[1], "--abi") == 0) {
        printf("%d\n", abi());
        return 0;
    }
    const char * reads[MAX_RULES], * execs[MAX_RULES], * write = NULL, * channel = NULL;
    int n_read = 0, n_exec = 0, i = 1, filtered = 1, abi_cap = 1 << 30;
    for (; i < argc && strcmp(argv[i], "--") != 0; i += 2) {
        if (i + 1 >= argc) die(2, "%s needs a value", argv[i]);
        const char * opt = argv[i], * path = argv[i + 1];
#ifdef FORNAX_AV_TEST
        if (strcmp(opt, "--test-landlock-abi") == 0) { abi_cap = atoi(path); continue; }
        if (strcmp(opt, "--test-filter") == 0) { filtered = strcmp(path, "off") == 0 ? 0 : strcmp(path, "log") == 0 ? 2 : strcmp(path, "fail") == 0 ? 3 : 1; continue; }
#endif
        int is_read = strcmp(opt, "--read") == 0, is_exec = strcmp(opt, "--exec") == 0;
        int is_connect = strcmp(opt, "--connect") == 0, is_write = strcmp(opt, "--write") == 0;
        if (!is_read && !is_exec && !is_connect && !is_write)
            die(2, "unknown option %s (usage: --abi, or [--connect SOCKET] [--read PATH]... --write DIR [--exec FILE]... -- PROGRAM [ARG]...)", opt);
        if (path[0] != '/') die(2, "%s %s: give a full path", opt, path);
        if (n_read == MAX_RULES || n_exec == MAX_RULES) die(2, "too many rules");
        if (is_read) reads[n_read++] = path;
        else if (is_exec) execs[n_exec++] = path;
        else if (is_connect) {
            if (channel) die(2, "one --connect socket only");
            channel = path;
        } else {
            if (write) die(2, "one --write folder only");
            write = path;
        }
    }
    if (i >= argc - 1) die(2, "no program to run after --");
    if (!write) die(2, "no --write folder");
    char ** program = argv + i + 1;
    int listed = 0;
    for (int k = 0; k < n_exec; k++) listed |= strcmp(execs[k], program[0]) == 0;
    if (!listed) die(2, "%s isn't one of the --exec files: it couldn't be run", program[0]);

    int found = abi();
    if (found < 4) {
        if (found < 0) die(3, "Landlock ABI -1: this kernel has no Landlock");
        if (found == 0) die(3, "Landlock ABI 0: Landlock is built into this kernel but turned off (it isn't in the lsm= boot parameter)");
        die(3, "Landlock ABI %d: confining the network needs ABI 4 (Linux 6.7)", found);
    }
    if (found > abi_cap) found = abi_cap < 4 ? 4 : abi_cap;
    int shared = check_private(write);

    struct ll_ruleset_attr attr = { fs_rights(found), net_rights(found), scopes(found) };
    size_t size = found >= 6 ? sizeof attr : 2 * sizeof(uint64_t);
    int ruleset = (int) syscall(SYS_landlock_create_ruleset, &attr, size, 0);
    if (ruleset < 0) die(1, "could not create a Landlock rule set: %s", strerror(errno));
    uint64_t handled = attr.handled_access_fs, reading = LL_FS_READ_FILE | LL_FS_READ_DIR;
    for (int k = 0; k < n_read; k++) rule(ruleset, reads[k], reading, handled, 1, 0);
    rule_fd(ruleset, shared, write, reading | LL_FS_WRITE_FILE | LL_FS_MAKE_REG | LL_FS_REMOVE_FILE | LL_FS_TRUNCATE, handled, 0);
    for (int k = 0; k < n_exec; k++) rule(ruleset, execs[k], LL_FS_EXECUTE | LL_FS_READ_FILE, handled, 0, 1);
    if (channel) {
        rule(ruleset, "/dev/null", LL_FS_READ_FILE | LL_FS_WRITE_FILE, handled, 0, 0);
        connect_stdin(channel);   // before the filter, which denies socket()
    }

    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) die(1, "could not set no_new_privs: %s", strerror(errno));
    if (syscall(SYS_landlock_restrict_self, ruleset, 0) != 0) die(1, "could not confine itself with Landlock: %s", strerror(errno));
    close(ruleset);
    if (filtered) filter_syscalls(filtered);
    // nothing open but the standard three goes on to the program (Java's process launch closes the rest already)
    syscall(SYS_close_range, 3U, ~0U, 0U);
    execv(program[0], program);
    return die(1, "could not run %s: %s", program[0], strerror(errno));
}
