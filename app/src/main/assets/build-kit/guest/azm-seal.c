/*
 * azm-seal PROGRAM [ARGUMENTS...]: runs PROGRAM where no process can open an Internet socket.
 * azm-seal --probe: tries to open sockets and prints what happened (for the seal's own check).
 *
 * AzeRRothMulti builds have no network. The no-network library (azm-nonet.so, preloaded in
 * every step) refuses lookups and connections and records where a program tried to go, but a
 * statically linked program does not load it. This seal is the kernel-level half: a seccomp
 * filter, inherited by every process the step starts and impossible to remove, that refuses
 * socket() for every family except local ones (Unix sockets and netlink) with EACCES, and
 * io_uring (which can open sockets) with ENOSYS. System calls of another ABI than the build
 * environment's own are refused too: the environment is 64-bit only.
 *
 * The build script compiles this file once with the kit's own compiler, checks the seal with
 * --probe (sealed, the probe must be refused Internet sockets and still get a Unix socket) and
 * then runs each step under it. Under PRoot the filter stacks on PRoot's own: a refusal wins over
 * PRoot's tracing, and PRoot still sees every other system call.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <stddef.h>
#include <stdio.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <unistd.h>

#if defined(__aarch64__)
#define AZM_AUDIT_ARCH AUDIT_ARCH_AARCH64
#elif defined(__x86_64__)
#define AZM_AUDIT_ARCH AUDIT_ARCH_X86_64
#else
#error "azm-seal supports the aarch64 build environment (and x86_64 for host tests)"
#endif

#define ARG0_LOW (offsetof(struct seccomp_data, args[0]))
#define REFUSE(code) BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | ((code) & SECCOMP_RET_DATA))
#define ALLOW BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW)

static int probe(void) {
    static const struct { int family; const char *name; } families[] = {
        {AF_INET, "inet"}, {AF_INET6, "inet6"}, {AF_UNIX, "unix"},
    };
    for (size_t i = 0; i < sizeof families / sizeof families[0]; i++) {
        int fd = socket(families[i].family, SOCK_STREAM | SOCK_CLOEXEC, 0);
        if (fd >= 0) {
            printf("%s=ok%s", families[i].name, i + 1 < sizeof families / sizeof families[0] ? " " : "\n");
            close(fd);
        } else {
            printf("%s=%s%s", families[i].name, errno == EACCES ? "EACCES" : strerror(errno),
                   i + 1 < sizeof families / sizeof families[0] ? " " : "\n");
        }
    }
    return 0;
}

int main(int argc, char **argv) {
    if (argc == 2 && strcmp(argv[1], "--probe") == 0) return probe();
    if (argc < 2) {
        fprintf(stderr, "usage: azm-seal PROGRAM [ARGUMENTS...] | azm-seal --probe\n");
        return 2;
    }
    struct sock_filter filter[] = {
        /* 0 */ BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
        /* 1 */ BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AZM_AUDIT_ARCH, 1, 0),
        /* 2 */ REFUSE(ENOSYS),
        /* 3 */ BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
#if defined(__x86_64__)
        /* x32 system calls share the architecture but set bit 30. */
        BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, 0x40000000, 0, 1),
        REFUSE(ENOSYS),
#endif
        /* socket(): the family decides; anything else skips the next five instructions. */
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_socket, 0, 5),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, ARG0_LOW),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AF_UNIX, 1, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AF_NETLINK, 0, 1),
        ALLOW,
        REFUSE(EACCES),
#ifdef __NR_io_uring_setup
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_io_uring_setup, 0, 1),
        REFUSE(ENOSYS),
#endif
        ALLOW,
    };
    struct sock_fprog program = {(unsigned short) (sizeof filter / sizeof filter[0]), filter};
    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) {
        fprintf(stderr, "azm-seal: no_new_privs refused: %s\n", strerror(errno));
        return 125;
    }
    if (prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &program) != 0) {
        fprintf(stderr, "azm-seal: the seccomp filter was refused: %s\n", strerror(errno));
        return 125;
    }
    execvp(argv[1], argv + 1);
    fprintf(stderr, "azm-seal: cannot run %s: %s\n", argv[1], strerror(errno));
    return 127;
}
