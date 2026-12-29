#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>

static pthread_mutex_t g_ipc_umask_mtx = PTHREAD_MUTEX_INITIALIZER;
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

#define IPC_STACK_BUF_SIZE 16384

static void throw_io(JNIEnv *env, const char *msg, int err) {
    jclass cls = (*env)->FindClass(env, "java/io/IOException");
    if (!cls) return;
    char buf[256];
    snprintf(buf, sizeof(buf), "%s (errno=%d: %s)", msg, err, strerror(err));
    (*env)->ThrowNew(env, cls, buf);
    (*env)->DeleteLocalRef(env, cls);
}

/* Bind and listen on a filesystem-path AF_UNIX socket (NOT abstract @socket, compatible with
 * SELinux Enforcing reverse-connect and Landlock ABI v6 LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET). */
JNIEXPORT jint JNICALL
Java_io_github_beingnoability_aegisbox_core_NativeUnixSocket_nativeBindListen(
        JNIEnv *env, jclass clazz, jstring jpath, jint mode) {
    (void)clazz;
    if (!jpath) {
        throw_io(env, "null socket path", EINVAL);
        return -1;
    }
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    if (!path) {
        throw_io(env, "GetStringUTFChars failed", EINVAL);
        return -1;
    }

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    if (strlen(path) >= sizeof(addr.sun_path)) {
        (*env)->ReleaseStringUTFChars(env, jpath, path);
        throw_io(env, "socket path too long", ENAMETOOLONG);
        return -1;
    }

    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        int e = errno;
        (*env)->ReleaseStringUTFChars(env, jpath, path);
        throw_io(env, "socket(AF_UNIX) failed", e);
        return -1;
    }

    unlink(path);
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, path, sizeof(addr.sun_path) - 1);

    /* Serialize process-wide umask(0177) around bind() across App threads */
    pthread_mutex_lock(&g_ipc_umask_mtx);
    mode_t old_mask = umask(0177);
    int rc = bind(fd, (struct sockaddr *)&addr, sizeof(addr));
    int bind_err = errno;
    umask(old_mask);
    pthread_mutex_unlock(&g_ipc_umask_mtx);
    if (rc != 0) {
        close(fd);
        (*env)->ReleaseStringUTFChars(env, jpath, path);
        throw_io(env, "bind(AF_UNIX) failed", bind_err);
        return -1;
    }

    chmod(path, (mode_t)(mode & 0777));
    (*env)->ReleaseStringUTFChars(env, jpath, path);

    if (listen(fd, 64) != 0) {
        int e = errno;
        close(fd);
        throw_io(env, "listen(AF_UNIX) failed", e);
        return -1;
    }

    return fd;
}

/* Accept a client connection and return the client fd. Optionally enforce peer UID == expectedUid
 * when expectedUid >= 0 (e.g., 0 for privileged aegisd). */
JNIEXPORT jint JNICALL
Java_io_github_beingnoability_aegisbox_core_NativeUnixSocket_nativeAccept(
        JNIEnv *env, jclass clazz, jint serverFd, jint expectedUid) {
    (void)clazz;
    if (serverFd < 0) {
        throw_io(env, "invalid server fd", EBADF);
        return -1;
    }
    int clientFd = accept4(serverFd, NULL, NULL, SOCK_CLOEXEC);
    if (clientFd < 0) {
        int e = errno;
        throw_io(env, "accept4(AF_UNIX) failed", e);
        return -1;
    }

    if (expectedUid >= 0) {
        struct ucred cred;
        socklen_t len = sizeof(cred);
        int gsrc = getsockopt(clientFd, SOL_SOCKET, SO_PEERCRED, &cred, &len);
        if (gsrc != 0 || (int)cred.uid != expectedUid) {
            int e = (gsrc != 0) ? errno : EACCES;
            close(clientFd);
            throw_io(env, "peer SO_PEERCRED uid rejected", e ? e : EACCES);
            return -1;
        }
    }
    return clientFd;
}

/* Uses stack bounce buffer + SetByteArrayRegion so Java heap is NEVER pinned across blocking read()! */
JNIEXPORT jint JNICALL
Java_io_github_beingnoability_aegisbox_core_NativeUnixSocket_nativeRead(
        JNIEnv *env, jclass clazz, jint fd, jbyteArray jbuf, jint off, jint len) {
    (void)clazz;
    if (fd < 0) {
        throw_io(env, "invalid fd", EBADF);
        return -1;
    }
    if (!jbuf) {
        throw_io(env, "null read buffer", EINVAL);
        return -1;
    }
    if (len == 0) return 0;
    jsize cap = (*env)->GetArrayLength(env, jbuf);
    if (off < 0 || len < 0 || off > cap - len) {
        throw_io(env, "read buffer bounds invalid", EINVAL);
        return -1;
    }

    jbyte tmp[IPC_STACK_BUF_SIZE];
    jint want = (len > IPC_STACK_BUF_SIZE) ? IPC_STACK_BUF_SIZE : len;
    ssize_t n;
    do {
        n = read(fd, tmp, (size_t)want);
    } while (n < 0 && errno == EINTR);
    if (n < 0) {
        throw_io(env, "read failed", errno);
        return -1;
    }
    if (n > 0) {
        (*env)->SetByteArrayRegion(env, jbuf, off, (jsize)n, tmp);
        if ((*env)->ExceptionCheck(env)) return -1;
    }
    return (jint)n;
}

/* Uses stack bounce buffer + GetByteArrayRegion so Java heap is NEVER pinned across blocking write()! */
JNIEXPORT void JNICALL
Java_io_github_beingnoability_aegisbox_core_NativeUnixSocket_nativeWriteAll(
        JNIEnv *env, jclass clazz, jint fd, jbyteArray jbuf, jint off, jint len) {
    (void)clazz;
    if (fd < 0) {
        throw_io(env, "invalid fd", EBADF);
        return;
    }
    if (!jbuf) {
        throw_io(env, "null write buffer", EINVAL);
        return;
    }
    if (len == 0) return;
    jsize cap = (*env)->GetArrayLength(env, jbuf);
    if (off < 0 || len < 0 || off > cap - len) {
        throw_io(env, "write buffer bounds invalid", EINVAL);
        return;
    }

    jbyte tmp[IPC_STACK_BUF_SIZE];
    jint written = 0;
    while (written < len) {
        jint chunk = len - written;
        if (chunk > IPC_STACK_BUF_SIZE) chunk = IPC_STACK_BUF_SIZE;
        (*env)->GetByteArrayRegion(env, jbuf, off + written, chunk, tmp);
        if ((*env)->ExceptionCheck(env)) return;

        jint sent = 0;
        while (sent < chunk) {
            ssize_t n = write(fd, tmp + sent, (size_t)(chunk - sent));
            if (n < 0) {
                if (errno == EINTR) continue;
                throw_io(env, "write failed", errno);
                return;
            }
            sent += (jint)n;
        }
        written += chunk;
    }
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_aegisbox_core_NativeUnixSocket_nativeShutdown(
        JNIEnv *env, jclass clazz, jint fd) {
    (void)env;
    (void)clazz;
    if (fd >= 0) {
        shutdown(fd, SHUT_RDWR);
    }
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_aegisbox_core_NativeUnixSocket_nativeClose(
        JNIEnv *env, jclass clazz, jint fd) {
    (void)env;
    (void)clazz;
    if (fd >= 0) {
        shutdown(fd, SHUT_RDWR);
        close(fd);
    }
}
