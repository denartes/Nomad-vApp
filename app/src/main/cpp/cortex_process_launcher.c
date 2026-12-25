#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <sys/types.h>
#include <unistd.h>

static int write_process_id(const char *path) {
    char value[32];
    int length = snprintf(value, sizeof(value), "%ld", (long)getpid());
    if (length <= 0 || (size_t)length >= sizeof(value)) {
        errno = EOVERFLOW;
        return -1;
    }

    int descriptor = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (descriptor < 0) return -1;

    size_t written = 0;
    while (written < (size_t)length) {
        ssize_t count = write(descriptor, value + written, (size_t)length - written);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) {
            int failure = errno == 0 ? EIO : errno;
            close(descriptor);
            errno = failure;
            return -1;
        }
        written += (size_t)count;
    }

    return close(descriptor);
}

int main(int argc, char **argv) {
    if (argc < 5 || strcmp(argv[1], "--pid-file") != 0 ||
        argv[2][0] == '\0' || strcmp(argv[3], "--") != 0 || argv[4][0] == '\0') {
        fprintf(stderr, "Invalid Cortex process launcher arguments.\n");
        return 125;
    }

    if (setsid() < 0) {
        fprintf(stderr, "setsid failed: %s\n", strerror(errno));
        return 126;
    }

    if (write_process_id(argv[2]) < 0) {
        fprintf(stderr, "Writing Cortex process ID failed: %s\n", strerror(errno));
        return 126;
    }

    execv(argv[4], &argv[4]);
    fprintf(stderr, "Starting Cortex failed: %s\n", strerror(errno));
    return errno == ENOENT ? 127 : 126;
}
