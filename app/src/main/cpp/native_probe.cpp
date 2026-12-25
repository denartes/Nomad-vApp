// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

#include <jni.h>

#include <algorithm>
#include <cerrno>
#include <chrono>
#include <csignal>
#include <cstdint>
#include <cstring>
#include <fcntl.h>
#include <poll.h>
#include <sstream>
#include <string>
#include <sys/mman.h>
#include <sys/ptrace.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/uio.h>
#include <sys/wait.h>
#include <unistd.h>
#include <vector>

extern char **environ;

namespace {

constexpr uintptr_t kNtPrstatus = 1;

std::string errorText(int error) {
    std::ostringstream out;
    out << "errno=" << error << " (" << std::strerror(error) << ")";
    return out.str();
}

std::string javaString(JNIEnv *env, jstring value) {
    const char *chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

bool writeAll(int fd, const void *data, size_t size) {
    const auto *bytes = static_cast<const uint8_t *>(data);
    size_t written = 0;
    while (written < size) {
        ssize_t count = write(fd, bytes + written, size - written);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) return false;
        written += static_cast<size_t>(count);
    }
    return true;
}

ssize_t writeCode(int fd, const void *data, size_t size, int *error) {
    errno = 0;
    ssize_t result;
    do {
        result = write(fd, data, size);
    } while (result < 0 && errno == EINTR);
    *error = errno;
    return result;
}

bool waitForChild(pid_t child, int *status, int timeoutMs) {
    const int intervalMs = 10;
    for (int elapsed = 0; elapsed < timeoutMs; elapsed += intervalMs) {
        pid_t result = waitpid(child, status, WNOHANG | WUNTRACED);
        if (result == child) return true;
        if (result < 0 && errno != EINTR) return false;
        usleep(intervalMs * 1000);
    }
    errno = ETIMEDOUT;
    return false;
}

std::string ptraceProbe() {
    std::ostringstream out;
    int tracePipe[2];
    if (pipe(tracePipe) != 0) {
        int error = errno;
        out << "pipe(ptraceme errno) failed " << errorText(error)
            << "\nptrace_probe_pass=false\n";
        return out.str();
    }
    pid_t child = fork();
    if (child < 0) {
        int error = errno;
        close(tracePipe[0]);
        close(tracePipe[1]);
        out << "fork=-1 " << errorText(error) << "\nptrace_probe_pass=false\n";
        return out.str();
    }
    if (child == 0) {
        close(tracePipe[0]);
        errno = 0;
        long traceResult = ptrace(PTRACE_TRACEME, 0, nullptr, nullptr);
        int traceError = errno;
        if (traceResult != 0) {
            writeAll(tracePipe[1], &traceError, sizeof(traceError));
            _exit(90);
        }
        close(tracePipe[1]);
        raise(SIGSTOP);
        syscall(SYS_getpid);
        _exit(0);
    }
    close(tracePipe[1]);

    int status = 0;
    bool reaped = false;
    auto cleanup = [&]() {
        if (!reaped) {
            kill(child, SIGKILL);
            while (waitpid(child, &status, 0) < 0 && errno == EINTR) {}
            reaped = true;
        }
    };
    bool initialWaited = waitForChild(child, &status, 2000);
    if (!initialWaited || !WIFSTOPPED(status)) {
        int error = errno;
        out << "waitpid(initial-stop) failed " << errorText(error) << "\n";
        int traceError = 0;
        ssize_t traceBytes = initialWaited
            ? read(tracePipe[0], &traceError, sizeof(traceError)) : -1;
        if (traceBytes == sizeof(traceError)) {
            out << "ptrace(PTRACE_TRACEME) return=-1 " << errorText(traceError) << "\n";
        } else if (initialWaited && WIFEXITED(status)) {
            out << "ptrace(PTRACE_TRACEME) child-exit-status=" << WEXITSTATUS(status)
                << " errno unavailable\n";
        }
        close(tracePipe[0]);
        cleanup();
        out << "ptrace_probe_pass=false\n";
        return out.str();
    }
    close(tracePipe[0]);
    out << "ptrace(PTRACE_TRACEME) return=0 errno=0 (success)\n";
    out << "waitpid(initial-stop) return=" << child
        << " child_state=stopped signal=" << WSTOPSIG(status) << "\n";

    struct Arm64Regs {
        uint64_t regs[31];
        uint64_t sp;
        uint64_t pc;
        uint64_t pstate;
    } regs{};
    iovec registerSet{&regs, sizeof(regs)};
    errno = 0;
    long getRegs = ptrace(PTRACE_GETREGSET, child,
                          reinterpret_cast<void *>(kNtPrstatus),
                          &registerSet);
    int getRegsError = errno;
    out << "ptrace(PTRACE_GETREGSET) return=" << getRegs << " " << errorText(getRegsError) << "\n";
    bool registersRead = getRegs == 0;

    bool registersWritten = false;
    if (registersRead) {
        regs.regs[0] ^= 1;
        registerSet.iov_len = sizeof(regs);
        errno = 0;
        long setRegs = ptrace(PTRACE_SETREGSET, child,
                              reinterpret_cast<void *>(kNtPrstatus),
                              &registerSet);
        int setRegsError = errno;
        out << "ptrace(PTRACE_SETREGSET) return=" << setRegs << " "
            << errorText(setRegsError) << "\n";
        registersWritten = setRegs == 0;
    }

    bool syscallEntry = false;
    bool syscallExit = false;
    errno = 0;
    long resume = ptrace(PTRACE_SYSCALL, child, nullptr, nullptr);
    int resumeError = errno;
    out << "ptrace(PTRACE_SYSCALL initial-resume) return=" << resume << " "
        << errorText(resumeError) << "\n";
    if (resume == 0 && waitForChild(child, &status, 2000) && WIFSTOPPED(status)) {
        regs = {};
        registerSet = {&regs, sizeof(regs)};
        errno = 0;
        getRegs = ptrace(PTRACE_GETREGSET, child,
                         reinterpret_cast<void *>(kNtPrstatus),
                         &registerSet);
        getRegsError = errno;
        syscallEntry = getRegs == 0 && regs.regs[8] == SYS_getpid;
        out << "syscall-entry-register-read=" << getRegs
            << " syscall-number-x8=" << regs.regs[8]
            << " expected=" << SYS_getpid << " " << errorText(getRegsError) << "\n";
        if (syscallEntry) {
            errno = 0;
            long exitResume = ptrace(PTRACE_SYSCALL, child, nullptr, nullptr);
            int exitResumeError = errno;
            out << "ptrace(PTRACE_SYSCALL exit-resume) return=" << exitResume << " "
                << errorText(exitResumeError) << "\n";
            if (exitResume == 0 && waitForChild(child, &status, 2000) && WIFSTOPPED(status)) {
                syscallExit = true;
                out << "syscall-exit-stop=observed signal=" << WSTOPSIG(status) << "\n";
            } else {
                out << "waitpid(syscall-exit) failed " << errorText(errno) << "\n";
            }
        }
    } else {
        int error = errno;
        out << "waitpid(syscall-stop) failed " << errorText(error) << "\n";
    }
    errno = 0;
    long continueResult = ptrace(PTRACE_CONT, child, nullptr, nullptr);
    int continueError = errno;
    out << "ptrace(PTRACE_CONT) return=" << continueResult << " "
        << errorText(continueError) << "\n";
    if (continueResult == 0 && waitForChild(child, &status, 2000) && WIFEXITED(status)) {
        out << "child-exit-status=" << WEXITSTATUS(status) << "\n";
        reaped = true;
    } else {
        out << "child-clean-exit=false\n";
        cleanup();
    }
    bool passed = registersRead && registersWritten && syscallEntry && syscallExit &&
                  reaped && WIFEXITED(status) && WEXITSTATUS(status) == 0;
    out << "ptrace_probe_pass=" << (passed ? "true" : "false") << "\n";
    return out.str();
}

std::string memoryProbe(const std::string &directory) {
    std::ostringstream out;
    errno = 0;
    const long pageSize = sysconf(_SC_PAGESIZE);
    int pageSizeError = errno;
    out << "sysconf(_SC_PAGESIZE) return=" << pageSize << " "
        << errorText(pageSizeError) << "\n";
    errno = 0;
    void *anonymous = mmap(nullptr, static_cast<size_t>(pageSize), PROT_READ | PROT_EXEC,
                           MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    int anonymousError = errno;
    out << "mmap(anonymous,PROT_READ|PROT_EXEC) return="
        << (anonymous == MAP_FAILED ? -1 : reinterpret_cast<uintptr_t>(anonymous))
        << " " << errorText(anonymousError) << "\n";
    bool anonymousOk = anonymous != MAP_FAILED;
    if (anonymousOk) {
        errno = 0;
        int result = munmap(anonymous, static_cast<size_t>(pageSize));
        int error = errno;
        out << "munmap(anonymous) return=" << result << " " << errorText(error) << "\n";
    }

    const uint8_t arm64Return42[] = {0x40, 0x05, 0x80, 0x52, 0xc0, 0x03, 0x5f, 0xd6};
    errno = 0;
    void *writable = mmap(nullptr, static_cast<size_t>(pageSize), PROT_READ | PROT_WRITE,
                          MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    int rwError = errno;
    bool transitionOk = false;
    int protectError = 0;
    int protectResult = -1;
    int returnedValue = -1;
    bool protectAttempted = false;
    if (writable != MAP_FAILED) {
        memcpy(writable, arm64Return42, sizeof(arm64Return42));
        errno = 0;
        protectResult = mprotect(writable, static_cast<size_t>(pageSize),
                                 PROT_READ | PROT_EXEC);
        protectError = errno;
        protectAttempted = true;
        if (protectResult == 0) {
            __builtin___clear_cache(static_cast<char *>(writable),
                                    static_cast<char *>(writable) + sizeof(arm64Return42));
            returnedValue = reinterpret_cast<int (*)()>(writable)();
            transitionOk = returnedValue == 42;
        }
        errno = 0;
        int unmapResult = munmap(writable, static_cast<size_t>(pageSize));
        int unmapError = errno;
        out << "munmap(transitioned-map) return=" << unmapResult << " "
            << errorText(unmapError) << "\n";
    }
    out << "mmap(anonymous,PROT_READ|PROT_WRITE) return="
        << (writable == MAP_FAILED ? -1 : reinterpret_cast<uintptr_t>(writable))
        << " " << errorText(rwError) << "\n"
        << "mprotect(PROT_READ|PROT_EXEC) return="
        << (!protectAttempted ? "not-attempted" : std::to_string(protectResult))
        << (!protectAttempted ? " errno=<not attempted>" : " " + errorText(protectError))
        << "\n"
        << "transition-executed-result=" << returnedValue << " expected=42\n";

    std::string filePath = directory + "/nomad-executable-mapping.bin";
    errno = 0;
    int file = open(filePath.c_str(), O_CREAT | O_TRUNC | O_RDWR | O_CLOEXEC, 0700);
    int openError = errno;
    bool fileMapOk = false;
    bool fileMapped = false;
    bool fileWritten = false;
    int fileMapError = 0;
    int fileResult = -1;
    int writeError = 0;
    ssize_t writeResult = file >= 0
        ? writeCode(file, arm64Return42, sizeof(arm64Return42), &writeError) : -1;
    bool writeSucceeded = writeResult == sizeof(arm64Return42);
    errno = 0;
    int truncateResult = writeSucceeded ? ftruncate(file, pageSize) : -1;
    int truncateError = errno;
    bool truncateSucceeded = truncateResult == 0;
    fileWritten = writeSucceeded && truncateSucceeded;
    uintptr_t fileMapAddress = 0;
    if (fileWritten) {
        errno = 0;
        void *mapped = mmap(nullptr, static_cast<size_t>(pageSize), PROT_READ | PROT_EXEC,
                            MAP_PRIVATE, file, 0);
        fileMapError = errno;
        if (mapped != MAP_FAILED) {
            fileMapped = true;
            fileMapAddress = reinterpret_cast<uintptr_t>(mapped);
            __builtin___clear_cache(static_cast<char *>(mapped),
                                    static_cast<char *>(mapped) + sizeof(arm64Return42));
            fileResult = reinterpret_cast<int (*)()>(mapped)();
            fileMapOk = fileResult == 42;
            errno = 0;
            int unmapResult = munmap(mapped, static_cast<size_t>(pageSize));
            int unmapError = errno;
            out << "munmap(file-backed-map) return=" << unmapResult << " "
                << errorText(unmapError) << "\n";
        }
    }
    out << "open(file-backed-map) return=" << file << " " << errorText(openError)
        << "\nwrite(file-backed-map) return="
        << (file < 0 ? "not-attempted" : std::to_string(writeResult))
        << (file < 0 ? " errno=<not attempted>" : " " + errorText(writeError))
        << "\nftruncate(file-backed-map) return="
        << (!writeSucceeded ? "not-attempted" : std::to_string(truncateResult))
        << (!writeSucceeded ? " errno=<not attempted>" : " " + errorText(truncateError))
        << "\n"
        << "mmap(file-backed,PROT_READ|PROT_EXEC) return="
        << (!fileWritten ? "not-attempted" : fileMapped
            ? std::to_string(fileMapAddress) : "-1") << " "
        << (!fileWritten ? "errno=<not attempted>" : errorText(fileMapError)) << "\n"
        << "file-backed-execution-result=" << fileResult << " expected=42 path=" << filePath
        << "\n";
    bool memfdOk = false;
    int memfdCreateError = 0;
    int memfdMapError = 0;
    int memfdResult = -1;
    int memfd = -1;
    bool memfdWriteOk = false;
    int memfdWriteError = 0;
    ssize_t memfdWriteResult = -1;
    bool memfdTruncateOk = false;
    int memfdTruncateError = 0;
    int memfdTruncateResult = -1;
    uintptr_t memfdMapAddress = 0;
    bool memfdMapped = false;
#if defined(__NR_memfd_create)
    errno = 0;
    memfd = static_cast<int>(syscall(__NR_memfd_create, "nomad-probe", 0));
    memfdCreateError = errno;
    memfdWriteResult = memfd >= 0
        ? writeCode(memfd, arm64Return42, sizeof(arm64Return42), &memfdWriteError) : -1;
    memfdWriteOk = memfdWriteResult == sizeof(arm64Return42);
    errno = 0;
    memfdTruncateResult = memfdWriteOk ? ftruncate(memfd, pageSize) : -1;
    memfdTruncateError = errno;
    memfdTruncateOk = memfdTruncateResult == 0;
    if (memfdTruncateOk) {
        errno = 0;
        void *mapped = mmap(nullptr, static_cast<size_t>(pageSize), PROT_READ | PROT_EXEC,
                            MAP_PRIVATE, memfd, 0);
        memfdMapError = errno;
        if (mapped != MAP_FAILED) {
            memfdMapped = true;
            memfdMapAddress = reinterpret_cast<uintptr_t>(mapped);
            __builtin___clear_cache(static_cast<char *>(mapped),
                                    static_cast<char *>(mapped) + sizeof(arm64Return42));
            memfdResult = reinterpret_cast<int (*)()>(mapped)();
            memfdOk = memfdResult == 42;
            errno = 0;
            int unmapResult = munmap(mapped, static_cast<size_t>(pageSize));
            int unmapError = errno;
            out << "munmap(memfd-map) return=" << unmapResult << " "
                << errorText(unmapError) << "\n";
        }
    }
    out << "syscall(memfd_create) return=" << memfd << " " << errorText(memfdCreateError)
        << "\nwrite(memfd) return="
        << (memfd < 0 ? "not-attempted" : std::to_string(memfdWriteResult))
        << (memfd < 0 ? " errno=<not attempted>" : " " + errorText(memfdWriteError))
        << "\nftruncate(memfd) return="
        << (!memfdWriteOk ? "not-attempted" : std::to_string(memfdTruncateResult))
        << (!memfdWriteOk ? " errno=<not attempted>" : " " + errorText(memfdTruncateError))
        << "\n";
#else
    memfdCreateError = ENOSYS;
#endif
    out << "mmap(memfd,PROT_READ|PROT_EXEC) return="
        << (!memfdTruncateOk ? "not-attempted" :
            memfdMapped ? std::to_string(memfdMapAddress) : "-1")
        << (!memfdTruncateOk ? " errno=<not attempted>" : " " + errorText(memfdMapError))
        << " execution-result=" << memfdResult << " expected=42\n"
        << "anonymous_exec_mapping_pass=" << (anonymousOk ? "true" : "false") << "\n"
        << "rw_to_rx_pass=" << (transitionOk ? "true" : "false") << "\n"
        << "file_mapping_pass=" << (fileMapOk ? "true" : "false") << "\n"
        << "memfd_mapping_pass=" << (memfdOk ? "true" : "false") << "\n";
    if (memfd >= 0) {
        errno = 0;
        int closeResult = close(memfd);
        int closeError = errno;
        out << "close(memfd) return=" << closeResult << " " << errorText(closeError) << "\n";
    }
    if (file >= 0) {
        errno = 0;
        int closeResult = close(file);
        int closeError = errno;
        out << "close(file-backed-map) return=" << closeResult << " "
            << errorText(closeError) << "\n";
    }
    errno = 0;
    int unlinkResult = unlink(filePath.c_str());
    int unlinkError = errno;
    out << "unlink(file-backed-map) return=" << unlinkResult << " "
        << errorText(unlinkError) << "\n";
    return out.str();
}

std::string runExecutable(const std::vector<std::string> &arguments, int timeoutMs) {
    std::ostringstream out;
    if (arguments.empty()) return "execve: no executable path\nexit_status=127\n";
    std::vector<char *> argv;
    argv.reserve(arguments.size() + 1);
    for (const auto &argument : arguments) {
        argv.push_back(const_cast<char *>(argument.c_str()));
    }
    argv.push_back(nullptr);
    int stdoutPipe[2] = {-1, -1}, stderrPipe[2] = {-1, -1}, errorPipe[2] = {-1, -1};
    if (pipe(stdoutPipe) != 0 || pipe(stderrPipe) != 0 || pipe(errorPipe) != 0) {
        int error = errno;
        for (int fd : {stdoutPipe[0], stdoutPipe[1], stderrPipe[0],
                       stderrPipe[1], errorPipe[0], errorPipe[1]}) {
            if (fd >= 0) close(fd);
        }
        return "pipe failed " + errorText(error) + "\nexit_status=127\n";
    }
    if (fcntl(errorPipe[1], F_SETFD, FD_CLOEXEC) < 0) {
        int error = errno;
        for (int fd : {stdoutPipe[0], stdoutPipe[1], stderrPipe[0],
                       stderrPipe[1], errorPipe[0], errorPipe[1]}) close(fd);
        return "fcntl(FD_CLOEXEC) failed " + errorText(error) + "\nexit_status=127\n";
    }
    pid_t child = fork();
    if (child < 0) {
        int error = errno;
        for (int fd : {stdoutPipe[0], stdoutPipe[1], stderrPipe[0],
                       stderrPipe[1], errorPipe[0], errorPipe[1]}) close(fd);
        return "fork failed " + errorText(error) + "\nexit_status=127\n";
    }
    if (child == 0) {
        setpgid(0, 0);
        dup2(stdoutPipe[1], STDOUT_FILENO);
        dup2(stderrPipe[1], STDERR_FILENO);
        close(stdoutPipe[0]); close(stdoutPipe[1]);
        close(stderrPipe[0]); close(stderrPipe[1]);
        close(errorPipe[0]);
        execve(argv[0], argv.data(), environ);
        int error = errno;
        write(errorPipe[1], &error, sizeof(error));
        _exit(127);
    }
    errno = 0;
    int groupResult = setpgid(child, child);
    int groupError = errno;
    close(stdoutPipe[1]); close(stderrPipe[1]); close(errorPipe[1]);
    int stdoutFlags = fcntl(stdoutPipe[0], F_GETFL);
    int stderrFlags = fcntl(stderrPipe[0], F_GETFL);
    int errorFlags = fcntl(errorPipe[0], F_GETFL);
    if (stdoutFlags < 0 || stderrFlags < 0 || errorFlags < 0 ||
        fcntl(stdoutPipe[0], F_SETFL, stdoutFlags | O_NONBLOCK) < 0 ||
        fcntl(stderrPipe[0], F_SETFL, stderrFlags | O_NONBLOCK) < 0 ||
        fcntl(errorPipe[0], F_SETFL, errorFlags | O_NONBLOCK) < 0) {
        int error = errno;
        kill(-child, SIGKILL);
        kill(child, SIGKILL);
        while (waitpid(child, nullptr, 0) < 0 && errno == EINTR) {}
        close(stdoutPipe[0]); close(stderrPipe[0]); close(errorPipe[0]);
        return "fcntl(O_NONBLOCK) failed " + errorText(error) + "\nexit_status=127\n";
    }
    std::string stdoutText, stderrText;
    int execError = 0;
    bool execErrorRead = false, stdoutOpen = true, stderrOpen = true, errorOpen = true;
    bool stdoutTruncated = false, stderrTruncated = false;
    int status = 0;
    bool exited = false, timedOut = false;
    std::string timeoutCleanup;
    const auto started = std::chrono::steady_clock::now();
    auto drain = [](int fd, std::string *destination, bool *open, bool *truncated) {
        char buffer[4096];
        while (*open) {
            ssize_t count = read(fd, buffer, sizeof(buffer));
            if (count > 0) {
                if (destination->size() < 65536) {
                    destination->append(buffer, std::min<size_t>(
                        static_cast<size_t>(count), 65536 - destination->size()));
                } else {
                    *truncated = true;
                }
            } else if (count == 0) {
                *open = false;
                close(fd);
            } else if (errno != EINTR && errno != EAGAIN) {
                *open = false;
                close(fd);
            } else {
                break;
            }
        }
    };
    while (!exited || stdoutOpen || stderrOpen || errorOpen) {
        pollfd descriptors[] = {
            {stdoutPipe[0], static_cast<short>(stdoutOpen ? POLLIN | POLLHUP : 0), 0},
            {stderrPipe[0], static_cast<short>(stderrOpen ? POLLIN | POLLHUP : 0), 0},
            {errorPipe[0], static_cast<short>(errorOpen ? POLLIN | POLLHUP : 0), 0}
        };
        poll(descriptors, 3, 20);
        if (stdoutOpen) drain(stdoutPipe[0], &stdoutText, &stdoutOpen, &stdoutTruncated);
        if (stderrOpen) drain(stderrPipe[0], &stderrText, &stderrOpen, &stderrTruncated);
        if (errorOpen) {
            ssize_t count = read(errorPipe[0], &execError, sizeof(execError));
            if (count == sizeof(execError)) execErrorRead = true;
            if (count == 0 || (count < 0 && errno != EINTR && errno != EAGAIN)) {
                errorOpen = false;
                close(errorPipe[0]);
            }
        }
        if (!exited) {
            pid_t waited = waitpid(child, &status, WNOHANG);
            if (waited == child) exited = true;
        }
        auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now() - started).count();
        if (elapsed >= timeoutMs && !exited) {
            timedOut = true;
            errno = 0;
            int groupKill = kill(-child, SIGKILL);
            int groupKillError = errno;
            int childKill = 0;
            int childKillError = 0;
            if (groupKill != 0) {
                errno = 0;
                childKill = kill(child, SIGKILL);
                childKillError = errno;
            }
            pid_t waited;
            do {
                waited = waitpid(child, &status, 0);
            } while (waited < 0 && errno == EINTR);
            timeoutCleanup = "timeout kill(-process-group) return=" +
                std::to_string(groupKill) + " " + errorText(groupKillError) +
                "\nwaitpid(timeout cleanup) return=" + std::to_string(waited) +
                " " + errorText(waited < 0 ? errno : 0) + "\n";
            if (groupKill != 0) {
                timeoutCleanup += "kill(child) return=" + std::to_string(childKill) +
                    " " + errorText(childKillError) + "\n";
            }
            exited = true;
        }
        if (exited && (stdoutOpen || stderrOpen || errorOpen) &&
            std::chrono::duration_cast<std::chrono::milliseconds>(
                std::chrono::steady_clock::now() - started).count() > timeoutMs + 1000) {
            kill(-child, SIGKILL);
            break;
        }
    }
    if (stdoutOpen) close(stdoutPipe[0]);
    if (stderrOpen) close(stderrPipe[0]);
    if (errorOpen) close(errorPipe[0]);
    auto duration = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now() - started).count();
    out << "execve-path=" << arguments[0] << "\n"
        << "setpgid(child) return=" << groupResult << " " << errorText(groupError) << "\n"
        << "execve-result=" << (execErrorRead ? -1 : 0) << " "
        << errorText(execErrorRead ? execError : 0) << "\n"
        << "stdout_truncated=" << (stdoutTruncated ? "true" : "false")
        << "\nstderr_truncated=" << (stderrTruncated ? "true" : "false")
        << "\nstdout:\n" << stdoutText << "\nstderr:\n" << stderrText << "\nexit_status=";
    if (timedOut) out << "TIMEOUT";
    else if (WIFEXITED(status)) out << WEXITSTATUS(status);
    else if (WIFSIGNALED(status)) out << "signal:" << WTERMSIG(status);
    else out << "unknown";
    out << "\nduration_ms=" << duration << "\n" << timeoutCleanup;
    return out.str();
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_org_nomad_vapp_NativeProbeBridge_nativeDeterministicResult(JNIEnv *, jobject) {
    return 0x4e4f4d41;
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_nomad_vapp_NativeProbeBridge_nativeMemoryProbe(JNIEnv *env, jobject, jstring directory) {
    return env->NewStringUTF(memoryProbe(javaString(env, directory)).c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_nomad_vapp_NativeProbeBridge_nativePtraceProbe(JNIEnv *env, jobject) {
    return env->NewStringUTF(ptraceProbe().c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_nomad_vapp_NativeProbeBridge_nativeRun(JNIEnv *env, jobject, jobjectArray javaArguments,
                                           jint timeoutMs) {
    std::vector<std::string> arguments;
    jsize count = env->GetArrayLength(javaArguments);
    for (jsize i = 0; i < count; ++i) {
        auto item = static_cast<jstring>(env->GetObjectArrayElement(javaArguments, i));
        arguments.push_back(javaString(env, item));
        env->DeleteLocalRef(item);
    }
    return env->NewStringUTF(runExecutable(arguments, timeoutMs).c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_nomad_vapp_NativeProbeBridge_nativeChmod(JNIEnv *env, jobject, jstring javaPath,
                                             jint mode) {
    std::string path = javaString(env, javaPath);
    errno = 0;
    int result = chmod(path.c_str(), static_cast<mode_t>(mode));
    int error = errno;
    std::ostringstream out;
    out << "chmod(path=" << path << ",mode=0" << std::oct << mode << std::dec
        << ") return=" << result << " " << errorText(error) << "\n";
    return env->NewStringUTF(out.str().c_str());
}
