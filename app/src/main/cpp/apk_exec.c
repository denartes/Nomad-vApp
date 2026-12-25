// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

#include <unistd.h>

int main(void) {
    static const char output[] = "APK_EXEC_OK\n";
    if (write(STDOUT_FILENO, output, sizeof(output) - 1) != sizeof(output) - 1) {
        return 1;
    }
    return 0;
}
