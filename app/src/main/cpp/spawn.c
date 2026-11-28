// JNI process spawner for tech.capullo.tubecapullo.agent.NativeProcess.
//
// java.lang.ProcessBuilder can exec PRoot, but it can't (a) put the child in its own session /
// process group, so stopping a run also stops every daemon the guest started (opencode serve,
// git...), (b) give the child a PTY, or (c) undo the signal state the child inherits from ART:
// blocked signals and SIGPIPE=SIG_IGN survive execve and break shell pipelines inside the guest.
//
// Everything that allocates happens before fork(): the app process is multithreaded, so only
// async-signal-safe calls are allowed in the child.
#define _GNU_SOURCE
#include <jni.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

static char **to_c_array(JNIEnv *env, jobjectArray array) {
    jsize n = (*env)->GetArrayLength(env, array);
    char **out = calloc((size_t)n + 1, sizeof(char *));
    if (!out) return NULL;
    for (jsize i = 0; i < n; i++) {
        jstring s = (jstring)(*env)->GetObjectArrayElement(env, array, i);
        const char *utf = (*env)->GetStringUTFChars(env, s, NULL);
        out[i] = strdup(utf ? utf : "");
        (*env)->ReleaseStringUTFChars(env, s, utf);
        (*env)->DeleteLocalRef(env, s);
    }
    return out;
}

static void free_c_array(char **array) {
    if (!array) return;
    for (char **p = array; *p; p++) free(*p);
    free(array);
}

static void throw_io(JNIEnv *env, const char *what, int err) {
    char message[256];
    snprintf(message, sizeof message, "%s: %s", what, strerror(err));
    jclass cls = (*env)->FindClass(env, "java/io/IOException");
    if (cls) (*env)->ThrowNew(env, cls, message);
}

// Child side, after fork(): only async-signal-safe calls from here on.
//
// Not close_range(2): Android 8-12's app seccomp policy doesn't allow it and *traps* it
// (SIGSYS kills the child) instead of failing with ENOSYS. Walking /proc/self/fd with raw
// getdents64 is allowed everywhere and touches only the fds that are actually open.
struct linux_dirent64 {
    unsigned long long d_ino;
    long long d_off;
    unsigned short d_reclen;
    unsigned char d_type;
    char d_name[];
};

static int close_fds_from_proc(int keep_max) {
    int dir = open("/proc/self/fd", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (dir < 0) return -1;
    char buf[4096];
    for (;;) {
        long n = syscall(SYS_getdents64, dir, buf, sizeof buf);
        if (n <= 0) break;
        for (long off = 0; off < n;) {
            struct linux_dirent64 *d = (struct linux_dirent64 *)(buf + off);
            off += d->d_reclen;
            int fd = 0, ok = d->d_name[0] != 0;
            for (const char *p = d->d_name; *p; p++) {
                if (*p < '0' || *p > '9') { ok = 0; break; }
                fd = fd * 10 + (*p - '0');
            }
            // Closing while iterating is fine: the kernel keeps the directory offset.
            if (ok && fd > keep_max && fd != dir) close(fd);
        }
    }
    close(dir);
    return 0;
}

static void close_inherited_fds(int keep_max) {
    if (close_fds_from_proc(keep_max) == 0) return;
    struct rlimit rl;
    long max = (getrlimit(RLIMIT_NOFILE, &rl) == 0 && rl.rlim_cur != RLIM_INFINITY) ? (long)rl.rlim_cur : 4096;
    if (max > 65536) max = 65536;
    for (long fd = keep_max + 1; fd < max; fd++) close((int)fd);
}

static void reset_signals(void) {
    sigset_t none;
    sigemptyset(&none);
    sigprocmask(SIG_SETMASK, &none, NULL);
    struct sigaction dfl;
    memset(&dfl, 0, sizeof dfl);
    dfl.sa_handler = SIG_DFL;
    for (int sig = 1; sig < NSIG; sig++) {
        if (sig == SIGKILL || sig == SIGSTOP) continue;
        sigaction(sig, &dfl, NULL);
    }
}

static void child_fail(int fd, const char *what) {
    // Reported on the output stream so the Kotlin side can surface it.
    const char *err = strerror(errno);
    dprintf(fd, "tubecapullo-agent: %s failed: %s\n", what, err);
    _exit(127);
}

/**
 * Returns [pid, stdinFd, outputFd]. stdout and stderr are merged into outputFd. With a PTY,
 * stdinFd and outputFd are two dups of the master side.
 */
JNIEXPORT jintArray JNICALL
Java_tech_capullo_tubecapullo_agent_NativeProcess_nativeSpawn(JNIEnv *env, jclass clazz, jobjectArray jargv,
                                                              jobjectArray jenv, jstring jcwd, jboolean use_pty,
                                                              jint rows, jint cols) {
    (void)clazz;
    char **argv = to_c_array(env, jargv);
    char **envp = to_c_array(env, jenv);
    const char *cwd_utf = (*env)->GetStringUTFChars(env, jcwd, NULL);
    char *cwd = strdup(cwd_utf ? cwd_utf : "/");
    (*env)->ReleaseStringUTFChars(env, jcwd, cwd_utf);
    if (!argv || !envp || !cwd || !argv[0]) {
        free_c_array(argv); free_c_array(envp); free(cwd);
        throw_io(env, "spawn: bad arguments", EINVAL);
        return NULL;
    }

    int in_pipe[2] = {-1, -1}, out_pipe[2] = {-1, -1};
    int master = -1;
    char slave_name[128] = {0};
    int err = 0;
    if (use_pty) {
        master = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC);
        if (master < 0 || grantpt(master) != 0 || unlockpt(master) != 0 ||
            ptsname_r(master, slave_name, sizeof slave_name) != 0) {
            err = errno;
            if (master >= 0) close(master);
            free_c_array(argv); free_c_array(envp); free(cwd);
            throw_io(env, "spawn: pty", err);
            return NULL;
        }
        struct winsize ws = {.ws_row = (unsigned short)(rows > 0 ? rows : 40),
                             .ws_col = (unsigned short)(cols > 0 ? cols : 120)};
        ioctl(master, TIOCSWINSZ, &ws);
    } else if (pipe2(in_pipe, O_CLOEXEC) != 0 || pipe2(out_pipe, O_CLOEXEC) != 0) {
        err = errno;
        if (in_pipe[0] >= 0) { close(in_pipe[0]); close(in_pipe[1]); }
        free_c_array(argv); free_c_array(envp); free(cwd);
        throw_io(env, "spawn: pipe", err);
        return NULL;
    }

    pid_t pid = fork();
    if (pid == 0) {
        // New session => new process group whose id is our pid; NativeProcess.kill() signals
        // the whole group.
        setsid();
        int out_fd;
        if (use_pty) {
            int slave = open(slave_name, O_RDWR);
            if (slave < 0) _exit(126);
            ioctl(slave, TIOCSCTTY, 0);
            dup2(slave, 0); dup2(slave, 1); dup2(slave, 2);
            out_fd = 1;
        } else {
            dup2(in_pipe[0], 0);
            dup2(out_pipe[1], 1);
            dup2(out_pipe[1], 2);
            out_fd = 1;
        }
        close_inherited_fds(2);
        reset_signals();
        if (chdir(cwd) != 0) child_fail(out_fd, "chdir");
        execve(argv[0], argv, envp);
        child_fail(out_fd, "execve");
    }
    err = errno;
    free_c_array(argv); free_c_array(envp); free(cwd);
    if (pid < 0) {
        if (use_pty) close(master);
        else { close(in_pipe[0]); close(in_pipe[1]); close(out_pipe[0]); close(out_pipe[1]); }
        throw_io(env, "spawn: fork", err);
        return NULL;
    }

    jint values[3];
    values[0] = pid;
    if (use_pty) {
        values[1] = dup(master);
        values[2] = master;
    } else {
        close(in_pipe[0]);
        close(out_pipe[1]);
        values[1] = in_pipe[1];
        values[2] = out_pipe[0];
    }
    jintArray result = (*env)->NewIntArray(env, 3);
    (*env)->SetIntArrayRegion(env, result, 0, 3, values);
    return result;
}

/** Exit status (0..255), 128+signal if killed, -2 if still running (noHang), <0 on error. */
JNIEXPORT jint JNICALL
Java_tech_capullo_tubecapullo_agent_NativeProcess_nativeWait(JNIEnv *env, jclass clazz, jint pid, jboolean no_hang) {
    (void)env; (void)clazz;
    int status = 0;
    pid_t r;
    do { r = waitpid(pid, &status, no_hang ? WNOHANG : 0); } while (r < 0 && errno == EINTR);
    if (r == 0) return -2;
    if (r < 0) return -1000 - errno;
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return -1;
}

/** Signals the child's whole process group, falling back to the pid itself. */
JNIEXPORT jint JNICALL
Java_tech_capullo_tubecapullo_agent_NativeProcess_nativeKill(JNIEnv *env, jclass clazz, jint pid, jint sig) {
    (void)env; (void)clazz;
    int r = kill(-pid, sig);
    if (r != 0 && errno == ESRCH) r = kill(pid, sig);
    return r == 0 ? 0 : -errno;
}

JNIEXPORT void JNICALL
Java_tech_capullo_tubecapullo_agent_NativeProcess_nativeResize(JNIEnv *env, jclass clazz, jint fd, jint rows, jint cols) {
    (void)env; (void)clazz;
    struct winsize ws = {.ws_row = (unsigned short)rows, .ws_col = (unsigned short)cols};
    ioctl(fd, TIOCSWINSZ, &ws);
}
