// fornax-av-sandbox: starts fornax-av's worker JVM confined by Landlock from its first instruction (#894). Apache-2.0.
// Linux only. Built by native/ffmpeg/build.sh beside libfornax_av, and shipped with it in the ffmpeg natives jar.
//
//   fornax-av-sandbox --abi
//       prints the Landlock ABI this kernel offers: 1 and up, 0 when Landlock is built in but off, -1 when there is none
//   fornax-av-sandbox [--read PATH]... --write DIR [--exec FILE]... [--unix DIR]... -- PROGRAM [ARG]...
//       confines itself, then runs PROGRAM (which must be one of the --exec files) with ARGs, in its own place (execve:
//       the same process, its pipes and its environment, as it was given them)
//
// A JVM can't confine itself with Landlock: landlock_restrict_self() confines the thread that calls it (and threads it
// starts later), and a JVM has dozens running by then. Confining every thread at once (LANDLOCK_RESTRICT_SELF_TSYNC) is
// in few kernels. This program is single-threaded: it confines itself, and Landlock and no_new_privs carry across
// execve, so every thread the JVM ever has is confined from its first instruction.
//
// The rule set, for every right the kernel's Landlock ABI knows (ABI 4 at least, or it refuses: exit 3):
//   --read PATH   read files, and list folders, beneath PATH (a file or a folder); a PATH that isn't there is skipped
//   --write DIR   read, write, make, truncate and remove files beneath DIR: the worker's shared-memory folder. One only.
//                 It must be a folder (not a link to one), owned by this user, with mode 0700, or this refuses (exit 4)
//   --exec FILE   read and run FILE (a regular file); nothing else may be run. The JVM and the kernel need java itself
//                 and its ELF interpreter (the dynamic loader); loading libraries maps them, which isn't running them
//   --unix DIR    connect to Unix sockets beneath DIR (ABI 9's right to resolve them; before 9 Landlock doesn't govern it)
// and no TCP bind or connect (ABI 4), no UDP bind, connect or send (ABI 10), no abstract Unix sockets or signals
// outside the domain (ABI 6). Everything else the file system rights cover is denied everywhere.
//
// Exit codes, when PROGRAM isn't run: 2 usage, 3 Landlock can't confine here (below ABI 4, or off), 4 the --write folder
// isn't private, 1 anything else. Each says why on standard error, one line starting "fornax-av-sandbox: ".
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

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

int main(int argc, char ** argv) {
    if (argc == 2 && strcmp(argv[1], "--abi") == 0) {
        printf("%d\n", abi());
        return 0;
    }
    const char * reads[MAX_RULES], * execs[MAX_RULES], * unixes[MAX_RULES], * write = NULL;
    int n_read = 0, n_exec = 0, n_unix = 0, i = 1;
    for (; i < argc && strcmp(argv[i], "--") != 0; i += 2) {
        if (i + 1 >= argc) die(2, "%s needs a path", argv[i]);
        const char * opt = argv[i], * path = argv[i + 1];
        if (path[0] != '/') die(2, "%s %s: give a full path", opt, path);
        if (n_read == MAX_RULES || n_exec == MAX_RULES || n_unix == MAX_RULES) die(2, "too many rules");
        if (strcmp(opt, "--read") == 0) reads[n_read++] = path;
        else if (strcmp(opt, "--exec") == 0) execs[n_exec++] = path;
        else if (strcmp(opt, "--unix") == 0) unixes[n_unix++] = path;
        else if (strcmp(opt, "--write") == 0) {
            if (write) die(2, "one --write folder only");
            write = path;
        } else die(2, "unknown option %s (usage: --abi, or [--read PATH]... --write DIR [--exec FILE]... [--unix DIR]... -- PROGRAM [ARG]...)", opt);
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
    int shared = check_private(write);

    struct ll_ruleset_attr attr = { fs_rights(found), net_rights(found), scopes(found) };
    size_t size = found >= 6 ? sizeof attr : 2 * sizeof(uint64_t);
    int ruleset = (int) syscall(SYS_landlock_create_ruleset, &attr, size, 0);
    if (ruleset < 0) die(1, "could not create a Landlock rule set: %s", strerror(errno));
    uint64_t handled = attr.handled_access_fs, reading = LL_FS_READ_FILE | LL_FS_READ_DIR;
    for (int k = 0; k < n_read; k++) rule(ruleset, reads[k], reading, handled, 1, 0);
    rule_fd(ruleset, shared, write, reading | LL_FS_WRITE_FILE | LL_FS_MAKE_REG | LL_FS_REMOVE_FILE | LL_FS_TRUNCATE, handled, 0);
    for (int k = 0; k < n_exec; k++) rule(ruleset, execs[k], LL_FS_EXECUTE | LL_FS_READ_FILE, handled, 0, 1);
    for (int k = 0; k < n_unix; k++) rule(ruleset, unixes[k], LL_FS_RESOLVE_UNIX, handled, 0, 0);

    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) die(1, "could not set no_new_privs: %s", strerror(errno));
    if (syscall(SYS_landlock_restrict_self, ruleset, 0) != 0) die(1, "could not confine itself with Landlock: %s", strerror(errno));
    close(ruleset);
    // nothing open but the standard three goes on to the program (Java's process launch closes the rest already)
    syscall(SYS_close_range, 3U, ~0U, 0U);
    execv(program[0], program);
    return die(1, "could not run %s: %s", program[0], strerror(errno));
}
