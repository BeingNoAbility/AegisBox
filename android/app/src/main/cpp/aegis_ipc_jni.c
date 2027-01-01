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
#include <sys/time.h>
#include <sys/uio.h>
#include <sys/un.h>
#include <unistd.h>

#define IPC_STACK_BUF_SIZE 16384
#define IPC_CTRL_BUF_MAX 1024

static void throw_io_class(JNIEnv *env, const char *cls_name, const char *msg, int err) {
    jclass cls = (*env)->FindClass(env, cls_name);
    if (!cls) return;
    char buf[256];
    snprintf(buf, sizeof(buf), "%s (errno=%d: %s)", msg, err, strerror(err));
    (*env)->ThrowNew(env, cls, buf);
    (*env)->DeleteLocalRef(env, cls);
}

static void throw_io(JNIEnv *env, const char *msg, int err) {
    throw_io_class(env, "java/io/IOException", msg, err);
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
        int e = errno;
        if (e == EAGAIN || e == EWOULDBLOCK) {
            throw_io_class(env, "java/net/SocketTimeoutException", "read timed out", e);
        } else {
            throw_io(env, "read failed", e);
        }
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
            ssize_t n = send(fd, tmp + sent, (size_t)(chunk - sent), MSG_NOSIGNAL);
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

/* Send a small binary control frame (1..1024 bytes) with an optional SCM_RIGHTS file descriptor.
 * Copies into a stack buffer via GetByteArrayRegion so Java heap is NEVER pinned across sendmsg().
 * Never closes sendFd — caller retains ownership (e.g. via ParcelFileDescriptor.use). */
JNIEXPORT void JNICALL
Java_io_github_beingnoability_aegisbox_core_NativeUnixSocket_nativeSendWithFd(
        JNIEnv *env, jclass clazz, jint fd, jbyteArray jbuf, jint off, jint len, jint sendFd) {
    (void)clazz;
    if (fd < 0) {
        throw_io(env, "invalid fd", EBADF);
        return;
    }
    if (!jbuf) {
        throw_io_class(env, "java/lang/IllegalArgumentException", "null send buffer", EINVAL);
        return;
    }
    jsize cap = (*env)->GetArrayLength(env, jbuf);
    if (off < 0 || len <= 0 || len > IPC_CTRL_BUF_MAX || off > cap - len) {
        throw_io_class(env, "java/lang/IllegalArgumentException", "sendWithFd buffer bounds invalid", EINVAL);
        return;
    }

    jbyte tmp[IPC_CTRL_BUF_MAX];
    (*env)->GetByteArrayRegion(env, jbuf, off, len, tmp);
    if ((*env)->ExceptionCheck(env)) return;

    struct iovec iov;
    iov.iov_base = tmp;
    iov.iov_len = (size_t)len;

    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;

    union {
        char buf[CMSG_SPACE(sizeof(int))];
        struct cmsghdr align;
    } cmsg_u;
    if (sendFd >= 0) {
        memset(&cmsg_u, 0, sizeof(cmsg_u));
        msg.msg_control = cmsg_u.buf;
        msg.msg_controllen = sizeof(cmsg_u.buf);
        struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
        if (!cmsg) {
            throw_io(env, "CMSG_FIRSTHDR failed", EINVAL);
            return;
        }
        cmsg->cmsg_level = SOL_SOCKET;
        cmsg->cmsg_type = SCM_RIGHTS;
        cmsg->cmsg_len = CMSG_LEN(sizeof(int));
        int fd_to_send = (int)sendFd;
        memcpy(CMSG_DATA(cmsg), &fd_to_send, sizeof(int));
    }

    ssize_t n;
    do {
        n = sendmsg(fd, &msg, MSG_NOSIGNAL);
    } while (n < 0 && errno == EINTR);
    if (n < 0) {
        int e = errno;
        if (e == EAGAIN || e == EWOULDBLOCK) {
            throw_io_class(env, "java/net/SocketTimeoutException", "sendmsg timed out", e);
        } else {
            throw_io(env, "sendmsg failed", e);
        }
        return;
    }
    if (n != (ssize_t)len) {
        throw_io(env, "sendmsg short write", EIO);
        return;
    }
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_aegisbox_core_NativeUnixSocket_nativeSetTimeouts(
        JNIEnv *env, jclass clazz, jint fd, jint readTimeoutMs, jint writeTimeoutMs) {
    (void)clazz;
    if (fd < 0) {
        throw_io(env, "invalid fd", EBADF);
        return;
    }
    if (readTimeoutMs >= 0) {
        struct timeval tv;
        tv.tv_sec = readTimeoutMs / 1000;
        tv.tv_usec = (readTimeoutMs % 1000) * 1000;
        if (setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv)) != 0) {
            throw_io(env, "setsockopt(SO_RCVTIMEO) failed", errno);
            return;
        }
    }
    if (writeTimeoutMs >= 0) {
        struct timeval tv;
        tv.tv_sec = writeTimeoutMs / 1000;
        tv.tv_usec = (writeTimeoutMs % 1000) * 1000;
        if (setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv)) != 0) {
            throw_io(env, "setsockopt(SO_SNDTIMEO) failed", errno);
            return;
        }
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
