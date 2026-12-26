// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

#include <stdio.h>

#ifndef PROBE_OUTPUT
#define PROBE_OUTPUT "LINUX_PROBE_OK\n"
#endif

int main(void) {
    fputs(PROBE_OUTPUT, stdout);
    return 0;
}
