#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

static void throw_io(JNIEnv *env, const char *msg, int err) {
    jclass cls = (*env)->FindClass(env, "java/io/IOException");
    if (!cls) return;
    char buf[256];
    snprintf(buf, sizeof(buf), "%s (errno=%d: %s)", msg, err, strerror(err));
    (*env)->ThrowNew(env, cls, buf);
}

/* Bind and listen on a filesystem-path AF_UNIX socket (NOT abstract @socket, compatible with
 * SELinux Enforcing reverse-connect and Landlock ABI v6 LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET). */
JNIEXPORT jint JNICALL
Java_com_aegisbox_app_core_NativeUnixSocket_nativeBindListen(
        JNIEnv *env, jclass clazz, jstring jpath, jint mode) {
    (void)clazz;
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    if (!path) {
        throw_io(env, "null socket path", EINVAL);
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

    if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        int e = errno;
        close(fd);
        (*env)->ReleaseStringUTFChars(env, jpath, path);
        throw_io(env, "bind(AF_UNIX) failed", e);
        return -1;
    }

    chmod(path, (mode_t)mode);
    (*env)->ReleaseStringUTFChars(env, jpath, path);

    if (listen(fd, 8) != 0) {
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
Java_com_aegisbox_app_core_NativeUnixSocket_nativeAccept(
        JNIEnv *env, jclass clazz, jint serverFd, jint expectedUid) {
    (void)clazz;
    int clientFd = accept4(serverFd, NULL, NULL, SOCK_CLOEXEC);
    if (clientFd < 0) {
        int e = errno;
        throw_io(env, "accept4(AF_UNIX) failed", e);
        return -1;
    }

    if (expectedUid >= 0) {
        struct ucred cred;
        socklen_t len = sizeof(cred);
        if (getsockopt(clientFd, SOL_SOCKET, SO_PEERCRED, &cred, &len) != 0 ||
            (int)cred.uid != expectedUid) {
            int e = errno;
            close(clientFd);
            throw_io(env, "peer SO_PEERCRED uid rejected", e ? e : EACCES);
            return -1;
        }
    }
    return clientFd;
}

JNIEXPORT jint JNICALL
Java_com_aegisbox_app_core_NativeUnixSocket_nativeRead(
        JNIEnv *env, jclass clazz, jint fd, jbyteArray jbuf, jint off, jint len) {
    (void)clazz;
    if (len <= 0) return 0;
    jsize cap = (*env)->GetArrayLength(env, jbuf);
    if (off < 0 || off + len > cap) {
        throw_io(env, "read buffer bounds invalid", EINVAL);
        return -1;
    }
    jbyte *buf = (*env)->GetByteArrayElements(env, jbuf, NULL);
    if (!buf) return -1;
    ssize_t n;
    do {
        n = read(fd, buf + off, (size_t)len);
    } while (n < 0 && errno == EINTR);
    int e = errno;
    (*env)->ReleaseByteArrayElements(env, jbuf, buf, 0);
    if (n < 0) {
        throw_io(env, "read failed", e);
        return -1;
    }
    return (jint)n;
}

JNIEXPORT void JNICALL
Java_com_aegisbox_app_core_NativeUnixSocket_nativeWriteAll(
        JNIEnv *env, jclass clazz, jint fd, jbyteArray jbuf, jint off, jint len) {
    (void)clazz;
    if (len <= 0) return;
    jsize cap = (*env)->GetArrayLength(env, jbuf);
    if (off < 0 || off + len > cap) {
        throw_io(env, "write buffer bounds invalid", EINVAL);
        return;
    }
    jbyte *buf = (*env)->GetByteArrayElements(env, jbuf, NULL);
    if (!buf) return;
    jint written = 0;
    int e = 0;
    while (written < len) {
        ssize_t n = write(fd, buf + off + written, (size_t)(len - written));
        if (n < 0) {
            if (errno == EINTR) continue;
            e = errno;
            break;
        }
        written += (jint)n;
    }
    (*env)->ReleaseByteArrayElements(env, jbuf, buf, JNI_ABORT);
    if (written < len) {
        throw_io(env, "write failed", e);
    }
}

JNIEXPORT void JNICALL
Java_com_aegisbox_app_core_NativeUnixSocket_nativeClose(
        JNIEnv *env, jclass clazz, jint fd) {
    (void)env;
    (void)clazz;
    if (fd >= 0) {
        shutdown(fd, SHUT_RDWR);
        close(fd);
    }
}
