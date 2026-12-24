#include <stdio.h>

#ifndef PROBE_OUTPUT
#define PROBE_OUTPUT "LINUX_PROBE_OK\n"
#endif

int main(void) {
    fputs(PROBE_OUTPUT, stdout);
    return 0;
}
