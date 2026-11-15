/* ipc-raw-client — a bare Unix-socket client for the IPC hardening
 * check.
 *
 * Connects to the socket path given as argv[1], writes stdin to it verbatim
 * (no newline added — the caller controls exactly what crosses the wire),
 * then reads and prints every reply line the server sends until it closes
 * the connection. Used to drive the overlong-line / readLine-desync case,
 * where a single malformed write must produce exactly one reply line, not
 * one error followed by a second command parsed out of the drained
 * remainder.
 *
 *   cc -o ipc-raw-client checks/ipc-raw-client.c
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc != 2) {
        fprintf(stderr, "usage: %s <socket-path>\n", argv[0]);
        return 1;
    }

    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) {
        perror("socket");
        return 1;
    }

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, argv[1], sizeof(addr.sun_path) - 1);

    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        perror("connect");
        close(fd);
        return 1;
    }

    char buf[8192];
    size_t total = 0;
    size_t n;
    while ((n = fread(buf + total, 1, sizeof(buf) - total, stdin)) > 0) {
        total += n;
        if (total == sizeof(buf)) break;
    }

    size_t sent = 0;
    while (sent < total) {
        ssize_t w = write(fd, buf + sent, total - sent);
        if (w <= 0) {
            perror("write");
            close(fd);
            return 1;
        }
        sent += (size_t)w;
    }

    ssize_t r;
    while ((r = read(fd, buf, sizeof(buf))) > 0) {
        fwrite(buf, 1, (size_t)r, stdout);
    }
    fflush(stdout);

    close(fd);
    return 0;
}
