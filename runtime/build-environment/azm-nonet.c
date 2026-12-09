/*
 * AzeRRothMulti: no network while a server builds.
 *
 * The build scripts preload this into every build step (LD_PRELOAD). Name lookups other than
 * localhost fail, and connections or datagrams to addresses off the device are refused. Each
 * attempt is written to $AZM_NETWORK_LOG (what, where, which program) so the app can say where
 * the build tried to download from. It is a backstop: the recipe already provides every declared
 * download and the environment has no resolver. Statically linked programs are not covered.
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <netdb.h>
#include <netinet/in.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

static void record(const char *what, const char *where) {
    char program[256] = "?";
    ssize_t length = readlink("/proc/self/exe", program, sizeof program - 1);
    if (length > 0) program[length] = 0;
    char line[768];
    int size = snprintf(line, sizeof line, "%s\t%s\t%s\n", what, where, program);
    if (size <= 0) return;
    if (size >= (int) sizeof line) size = sizeof line - 1;
    const char *log = getenv("AZM_NETWORK_LOG");
    if (log != NULL && log[0] == '/') {
        int fd = open(log, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
        if (fd >= 0) {
            ssize_t ignored = write(fd, line, (size_t) size);
            (void) ignored;
            close(fd);
        }
    }
    dprintf(2, "azm: blocked network access during the build: %s %s (%s)\n", what, where, program);
}

static int local_address(const struct sockaddr *address) {
    if (address == NULL) return 1;
    if (address->sa_family == AF_INET) {
        const struct sockaddr_in *in = (const struct sockaddr_in *) address;
        return (ntohl(in->sin_addr.s_addr) >> 24) == 127;
    }
    if (address->sa_family == AF_INET6) {
        const struct sockaddr_in6 *in6 = (const struct sockaddr_in6 *) address;
        if (IN6_IS_ADDR_LOOPBACK(&in6->sin6_addr)) return 1;
        return IN6_IS_ADDR_V4MAPPED(&in6->sin6_addr) && in6->sin6_addr.s6_addr[12] == 127;
    }
    return 1; /* Unix sockets and other families stay on the device. */
}

static void describe(const struct sockaddr *address, char *text, size_t size) {
    snprintf(text, size, "?");
    if (address->sa_family == AF_INET)
        inet_ntop(AF_INET, &((const struct sockaddr_in *) address)->sin_addr, text, (socklen_t) size);
    else if (address->sa_family == AF_INET6)
        inet_ntop(AF_INET6, &((const struct sockaddr_in6 *) address)->sin6_addr, text, (socklen_t) size);
}

static int local_name(const char *node) {
    return node == NULL || strcmp(node, "localhost") == 0 || strcmp(node, "ip6-localhost") == 0
        || strcmp(node, "::1") == 0 || strncmp(node, "127.", 4) == 0;
}

int connect(int fd, const struct sockaddr *address, socklen_t length) {
    static int (*real)(int, const struct sockaddr *, socklen_t);
    if (real == NULL) real = (int (*)(int, const struct sockaddr *, socklen_t)) dlsym(RTLD_NEXT, "connect");
    if (!local_address(address)) {
        char text[INET6_ADDRSTRLEN] = "?";
        describe(address, text, sizeof text);
        record("connect", text);
        errno = ENETUNREACH;
        return -1;
    }
    return real(fd, address, length);
}

ssize_t sendto(int fd, const void *buffer, size_t length, int flags, const struct sockaddr *address, socklen_t size) {
    static ssize_t (*real)(int, const void *, size_t, int, const struct sockaddr *, socklen_t);
    if (real == NULL) real = (ssize_t (*)(int, const void *, size_t, int, const struct sockaddr *, socklen_t)) dlsym(RTLD_NEXT, "sendto");
    if (address != NULL && !local_address(address)) {
        char text[INET6_ADDRSTRLEN] = "?";
        describe(address, text, sizeof text);
        record("send", text);
        errno = ENETUNREACH;
        return -1;
    }
    return real(fd, buffer, length, flags, address, size);
}

int getaddrinfo(const char *node, const char *service, const struct addrinfo *hints, struct addrinfo **result) {
    static int (*real)(const char *, const char *, const struct addrinfo *, struct addrinfo **);
    if (real == NULL) real = (int (*)(const char *, const char *, const struct addrinfo *, struct addrinfo **)) dlsym(RTLD_NEXT, "getaddrinfo");
    if (!local_name(node)) {
        record("lookup", node);
        return EAI_FAIL;
    }
    return real(node, service, hints, result);
}

struct hostent *gethostbyname(const char *name) {
    static struct hostent *(*real)(const char *);
    if (real == NULL) real = (struct hostent *(*)(const char *)) dlsym(RTLD_NEXT, "gethostbyname");
    if (!local_name(name)) {
        record("lookup", name);
        h_errno = HOST_NOT_FOUND;
        return NULL;
    }
    return real(name);
}
