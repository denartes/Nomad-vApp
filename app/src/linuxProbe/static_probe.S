.section .rodata
message:
    .ascii "LINUX_STATIC_OK\n"

.section .text
.global _start
.type _start, %function
_start:
    mov x0, #1
    adrp x1, message
    add x1, x1, :lo12:message
    mov x2, #16
    mov x8, #64
    svc #0
    mov x0, #0
    mov x8, #93
    svc #0
.size _start, .-_start
