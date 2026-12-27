/*
 * libaegis-sysvshm.so — Zero-libc-dependency (DT_NEEDED: none) SysV SHM shim for Android GKI
 * kernels built without CONFIG_SYSVIPC (GKI 5.15 - 6.12+).
 *
 * - Passes through natively if kernel supports SYS_shmget (Tier 2 kernels).
 * - When kernel returns -ENOSYS, emulates shmget/shmat/shmdt/shmctl across processes using
 *   file-backed shared memory in /dev/shm/.aegis_shm_<id> + mmap(MAP_SHARED) so X11 MIT-SHM,
 *   Chromium, Firefox, and Electron share memory cleanly across separate container processes.
 * - Zero Bionic/glibc/musl DT_NEEDED dependencies: works identically under Alpine musl, Debian/Ubuntu
 *   glibc, Arch, Fedora, and both 4KB & 16KB page-size kernels.
 */

#include <stddef.h>
#include <stdint.h>

#define ENOSYS 38
#define EINVAL 22
#define ENOENT 2
#define EEXIST 17
#define ENOMEM 12

#define O_RDWR 2
#define O_CREAT 0100
#define O_EXCL 0200
#define O_CLOEXEC 02000000
#define AT_FDCWD (-100)

#define PROT_READ 1
#define PROT_WRITE 2
#define MAP_SHARED 0x01
#define MAP_FAILED ((void *)-1)

#define IPC_PRIVATE 0
#define IPC_CREAT 01000
#define IPC_EXCL 02000
#define IPC_RMID 0
#define IPC_STAT 2
#define SHM_RDONLY 010000

/* Linux syscall numbers for aarch64 & x86_64 */
#if defined(__aarch64__)
#define NR_openat    56
#define NR_close     57
#define NR_ftruncate 46
#define NR_fstat     80
#define NR_unlinkat  35
#define NR_mmap      222
#define NR_munmap    215
#define NR_getpid    172
#define NR_shmget    194
#define NR_shmctl    195
#define NR_shmat     196
#define NR_shmdt     197
#define NR_lseek     62

static inline long raw_syscall6(long n, long a0, long a1, long a2, long a3, long a4, long a5) {
    register long x8 __asm__("x8") = n;
    register long x0 __asm__("x0") = a0;
    register long x1 __asm__("x1") = a1;
    register long x2 __asm__("x2") = a2;
    register long x3 __asm__("x3") = a3;
    register long x4 __asm__("x4") = a4;
    register long x5 __asm__("x5") = a5;
    __asm__ __volatile__("svc 0"
                         : "+r"(x0)
                         : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5)
                         : "memory", "cc");
    return x0;
}
#elif defined(__x86_64__)
#define NR_openat    257
#define NR_close     3
#define NR_ftruncate 77
#define NR_fstat     5
#define NR_unlinkat  263
#define NR_mmap      9
#define NR_munmap    11
#define NR_getpid    39
#define NR_shmget    29
#define NR_shmctl    31
#define NR_shmat     30
#define NR_shmdt     67
#define NR_lseek     8

static inline long raw_syscall6(long n, long a0, long a1, long a2, long a3, long a4, long a5) {
    long ret;
    register long r10 __asm__("r10") = a3;
    register long r8  __asm__("r8")  = a4;
    register long r9  __asm__("r9")  = a5;
    __asm__ __volatile__("syscall"
                         : "=a"(ret)
                         : "a"(n), "D"(a0), "S"(a1), "d"(a2), "r"(r10), "r"(r8), "r"(r9)
                         : "rcx", "r11", "memory");
    return ret;
}
#else
#error "Unsupported architecture for libaegis-sysvshm"
#endif

static inline long sc1(long n, long a0) { return raw_syscall6(n, a0, 0, 0, 0, 0, 0); }
static inline long sc2(long n, long a0, long a1) { return raw_syscall6(n, a0, a1, 0, 0, 0, 0); }
static inline long sc3(long n, long a0, long a1, long a2) { return raw_syscall6(n, a0, a1, a2, 0, 0, 0); }
static inline long sc4(long n, long a0, long a1, long a2, long a3) { return raw_syscall6(n, a0, a1, a2, a3, 0, 0); }

/* Lightweight spinlock */
static volatile int g_lock = 0;
static inline void lock_acquire(void) {
    while (__sync_lock_test_and_set(&g_lock, 1)) {
#if defined(__aarch64__)
        __asm__ __volatile__("yield");
#else
        __asm__ __volatile__("pause");
#endif
    }
}
static inline void lock_release(void) {
    __sync_lock_release(&g_lock);
}

#define MAX_MAPPINGS 512
struct shm_map_entry {
    void *addr;
    size_t len;
    int shmid;
    int in_use;
};

static struct shm_map_entry g_maps[MAX_MAPPINGS];
static volatile int g_seq = 1;
static volatile int g_kernel_has_sysvipc = -1; /* -1 unknown, 0 no, 1 yes */

static void fmt_shm_path(char *buf, int shmid) {
    const char *prefix = "/dev/shm/.aegis_shm_";
    int i = 0;
    while (prefix[i]) {
        buf[i] = prefix[i];
        i++;
    }
    const char *hex = "0123456789abcdef";
    uint32_t v = (uint32_t)shmid;
    for (int s = 28; s >= 0; s -= 4) {
        buf[i++] = hex[(v >> s) & 0xf];
    }
    buf[i] = '\0';
}

static size_t file_size_fd(int fd) {
    /* SEEK_END = 2 */
    long sz = sc3(NR_lseek, fd, 0, 2);
    if (sz < 0) return 0;
    sc3(NR_lseek, fd, 0, 0);
    return (size_t)sz;
}

static int probe_kernel_sysvipc(void) {
    int st = g_kernel_has_sysvipc;
    if (st >= 0) return st;
    long r = sc3(NR_shmget, IPC_PRIVATE, 4096, IPC_CREAT | 0600);
    if (r == -ENOSYS) {
        g_kernel_has_sysvipc = 0;
        return 0;
    }
    if (r >= 0) {
        sc3(NR_shmctl, r, IPC_RMID, 0);
    }
    g_kernel_has_sysvipc = 1;
    return 1;
}

__attribute__((visibility("default")))
int shmget(int key, size_t size, int shmflg) {
    if (probe_kernel_sysvipc()) {
        long r = sc3(NR_shmget, key, (long)size, shmflg);
        return (r < 0) ? -1 : (int)r;
    }

    int shmid;
    if (key == IPC_PRIVATE) {
        int pid = (int)sc1(NR_getpid, 0);
        int seq = __sync_fetch_and_add(&g_seq, 1) & 0x0FFF;
        shmid = 0x10000000 | ((pid & 0xFFFF) << 12) | seq;
        if (shmid <= 0) shmid = 0x10000001;
    } else {
        shmid = (int)(0x20000000 | ((uint32_t)key & 0x0FFFFFFF));
    }

    char path[64];
    fmt_shm_path(path, shmid);

    int oflags = O_RDWR | O_CLOEXEC;
    if (key == IPC_PRIVATE || (shmflg & IPC_CREAT)) {
        oflags |= O_CREAT;
        if ((shmflg & IPC_CREAT) && (shmflg & IPC_EXCL)) {
            oflags |= O_EXCL;
        }
    }

    int mode = (shmflg & 0777);
    if (mode == 0) mode = 0666;
    /* Ensure group/world read-write when requested by X11 MIT-SHM */
    long fd = sc4(NR_openat, AT_FDCWD, (long)path, oflags, mode);
    if (fd < 0) {
        return -1;
    }

    if (size > 0) {
        size_t cur = file_size_fd((int)fd);
        if (cur < size) {
            long tr = sc2(NR_ftruncate, fd, (long)size);
            if (tr < 0) {
                sc1(NR_close, fd);
                return -1;
            }
        }
    }
    sc1(NR_close, fd);
    return shmid;
}

__attribute__((visibility("default")))
void *shmat(int shmid, const void *shmaddr, int shmflg) {
    if (probe_kernel_sysvipc()) {
        long r = sc3(NR_shmat, shmid, (long)shmaddr, shmflg);
        return (r < 0 && r > -4096) ? MAP_FAILED : (void *)r;
    }

    char path[64];
    fmt_shm_path(path, shmid);
    long fd = sc4(NR_openat, AT_FDCWD, (long)path, O_RDWR | O_CLOEXEC, 0);
    if (fd < 0) {
        return MAP_FAILED;
    }

    size_t sz = file_size_fd((int)fd);
    if (sz == 0) sz = 4096;

    int prot = PROT_READ | ((shmflg & SHM_RDONLY) ? 0 : PROT_WRITE);
    long addr = raw_syscall6(NR_mmap, (long)shmaddr, (long)sz, prot, MAP_SHARED, fd, 0);
    sc1(NR_close, fd);

    if (addr < 0 && addr > -4096) {
        return MAP_FAILED;
    }

    lock_acquire();
    for (int i = 0; i < MAX_MAPPINGS; i++) {
        if (!g_maps[i].in_use) {
            g_maps[i].addr = (void *)addr;
            g_maps[i].len = sz;
            g_maps[i].shmid = shmid;
            g_maps[i].in_use = 1;
            break;
        }
    }
    lock_release();
    return (void *)addr;
}

__attribute__((visibility("default")))
int shmdt(const void *shmaddr) {
    if (probe_kernel_sysvipc()) {
        long r = sc1(NR_shmdt, (long)shmaddr);
        return (r < 0) ? -1 : 0;
    }

    size_t len = 0;
    lock_acquire();
    for (int i = 0; i < MAX_MAPPINGS; i++) {
        if (g_maps[i].in_use && g_maps[i].addr == shmaddr) {
            len = g_maps[i].len;
            g_maps[i].in_use = 0;
            g_maps[i].addr = NULL;
            g_maps[i].len = 0;
            break;
        }
    }
    lock_release();

    if (len == 0) {
        return -1;
    }
    long r = sc2(NR_munmap, (long)shmaddr, (long)len);
    return (r < 0) ? -1 : 0;
}

/* Minimal struct shmid_ds layout subset for IPC_STAT size query */
struct aegis_shmid_ds {
    uint8_t shm_perm[48];
    size_t shm_segsz;
    uint8_t pad[64];
};

__attribute__((visibility("default")))
int shmctl(int shmid, int cmd, void *buf) {
    if (probe_kernel_sysvipc()) {
        long r = sc3(NR_shmctl, shmid, cmd, (long)buf);
        return (r < 0) ? -1 : (int)r;
    }

    char path[64];
    fmt_shm_path(path, shmid);

    if (cmd == IPC_RMID) {
        sc3(NR_unlinkat, AT_FDCWD, (long)path, 0);
        return 0;
    }
    if (cmd == IPC_STAT && buf != NULL) {
        long fd = sc4(NR_openat, AT_FDCWD, (long)path, O_RDWR | O_CLOEXEC, 0);
        if (fd < 0) return -1;
        size_t sz = file_size_fd((int)fd);
        sc1(NR_close, fd);
        uint8_t *p = (uint8_t *)buf;
        for (size_t i = 0; i < sizeof(struct aegis_shmid_ds); i++) p[i] = 0;
        ((struct aegis_shmid_ds *)buf)->shm_segsz = sz;
        return 0;
    }
    return 0;
}
