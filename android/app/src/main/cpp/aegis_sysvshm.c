/*
 * libaegis-sysvshm.so — Zero-libc-dependency (DT_NEEDED: none) SysV SHM shim for Android GKI
 * kernels built without CONFIG_SYSVIPC (GKI 5.15 - 6.12+).
 *
 * - Passes through natively if kernel supports SYS_shmget (Tier 2 kernels).
 * - When kernel returns -ENOSYS, emulates shmget/shmat/shmdt/shmctl across processes using
 *   file-backed shared memory in /dev/shm/.aegis_shm_<id> + mmap(MAP_SHARED) so X11 MIT-SHM,
 *   Chromium, Firefox, and Electron share memory cleanly across separate container processes.
 * - Zero Bionic/glibc/musl DT_NEEDED dependencies, zero global UND symbols (compiled with
 *   -mno-outline-atomics -fno-builtin -Wl,--no-undefined): works identically under Alpine musl,
 *   Debian/Ubuntu glibc, Arch, Fedora, and both 4KB & 16KB page-size kernels.
 */

#include <stddef.h>
#include <stdint.h>

#define EPERM   1
#define ENOENT  2
#define ENOMEM  12
#define EACCES  13
#define EFAULT  14
#define EEXIST  17
#define EINVAL  22
#define ENOSYS  38

#define O_RDONLY  0
#define O_RDWR    2
#define O_CREAT   0100
#define O_EXCL    0200
#define O_CLOEXEC 02000000
#define AT_FDCWD  (-100)

#define PROT_READ  1
#define PROT_WRITE 2
#define MAP_SHARED 0x01
#define MAP_FIXED  0x10
#define MAP_FAILED ((void *)-1)

#define IPC_PRIVATE 0
#define IPC_CREAT   01000
#define IPC_EXCL    02000
#define IPC_64      0x0100

#define IPC_RMID    0
#define IPC_SET     1
#define IPC_STAT    2
#define SHM_STAT    13

#define SHM_RDONLY  010000
#define SHM_RND     020000
#define SHM_REMAP   040000
#define SHM_DEST    01000

/* Weak errno accessors: resolved at load time by glibc/musl (__errno_location) or Bionic (__errno).
 * Weak undefined symbols never fail DF_BIND_NOW / RTLD_NOW even if absent. */
__attribute__((weak)) extern int *__errno_location(void);
__attribute__((weak)) extern int *__errno(void);

static void set_errno(int err) {
    if (__errno_location) {
        *__errno_location() = err;
    } else if (__errno) {
        *__errno() = err;
    }
}

/* Linux syscall numbers & kernel struct stat for aarch64 & x86_64 */
#if defined(__aarch64__)
#define NR_openat    56
#define NR_close     57
#define NR_ftruncate 46
#define NR_fchmod    52
#define NR_fstat     80
#define NR_unlinkat  35
#define NR_renameat2 276
#define NR_mmap      222
#define NR_munmap    215
#define NR_getpid    172
#define NR_shmget    194
#define NR_shmctl    195
#define NR_shmat     196
#define NR_shmdt     197

struct aegis_kstat {
    uint64_t st_dev;
    uint64_t st_ino;
    uint32_t st_mode;
    uint32_t st_nlink;
    uint32_t st_uid;
    uint32_t st_gid;
    uint64_t st_rdev;
    uint64_t __pad1;
    int64_t  st_size;
    int32_t  st_blksize;
    int32_t  __pad2;
    int64_t  st_blocks;
    int64_t  st_atime_sec;
    uint64_t st_atime_nsec;
    int64_t  st_mtime_sec;
    uint64_t st_mtime_nsec;
    int64_t  st_ctime_sec;
    uint64_t st_ctime_nsec;
    uint32_t __unused4;
    uint32_t __unused5;
};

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
#define NR_fchmod    91
#define NR_fstat     5
#define NR_unlinkat  263
#define NR_renameat2 316
#define NR_mmap      9
#define NR_munmap    11
#define NR_getpid    39
#define NR_shmget    29
#define NR_shmctl    31
#define NR_shmat     30
#define NR_shmdt     67

struct aegis_kstat {
    uint64_t st_dev;
    uint64_t st_ino;
    uint64_t st_nlink;
    uint32_t st_mode;
    uint32_t st_uid;
    uint32_t st_gid;
    uint32_t __pad0;
    uint64_t st_rdev;
    int64_t  st_size;
    int64_t  st_blksize;
    int64_t  st_blocks;
    int64_t  st_atime_sec;
    uint64_t st_atime_nsec;
    int64_t  st_mtime_sec;
    uint64_t st_mtime_nsec;
    int64_t  st_ctime_sec;
    uint64_t st_ctime_nsec;
    int64_t  __linux_unused[3];
};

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
static inline long sc5(long n, long a0, long a1, long a2, long a3, long a4) { return raw_syscall6(n, a0, a1, a2, a3, a4, 0); }

/* Exact Linux UAPI 64-bit struct ipc64_perm (48 bytes) & struct shmid64_ds (112 bytes) */
struct aegis_ipc64_perm {
    int32_t  key;
    uint32_t uid;
    uint32_t gid;
    uint32_t cuid;
    uint32_t cgid;
    uint32_t mode;
    uint16_t seq;
    uint16_t __pad2;
    uint32_t __align_pad;
    uint64_t __unused1;
    uint64_t __unused2;
};

struct aegis_shmid64_ds {
    struct aegis_ipc64_perm shm_perm;
    size_t   shm_segsz;
    int64_t  shm_atime;
    int64_t  shm_dtime;
    int64_t  shm_ctime;
    int32_t  shm_cpid;
    int32_t  shm_lpid;
    uint64_t shm_nattch;
    uint64_t __unused4;
    uint64_t __unused5;
};

_Static_assert(sizeof(struct aegis_ipc64_perm) == 48, "ipc64_perm must be 48 bytes");
_Static_assert(sizeof(struct aegis_shmid64_ds) == 112, "shmid64_ds must be 112 bytes");

/* Lightweight spinlock (built with -mno-outline-atomics on aarch64 so zero helper calls are emitted) */
static volatile int g_lock = 0;
static inline void lock_acquire(void) {
    while (__atomic_exchange_n(&g_lock, 1, __ATOMIC_ACQUIRE)) {
#if defined(__aarch64__)
        __asm__ __volatile__("yield");
#else
        __asm__ __volatile__("pause");
#endif
    }
}
static inline void lock_release(void) {
    __atomic_store_n(&g_lock, 0, __ATOMIC_RELEASE);
}

#define MAX_MAPPINGS 2048
struct shm_map_entry {
    void *addr;
    size_t len;
    int shmid;
    int in_use;
};

static struct shm_map_entry g_maps[MAX_MAPPINGS];
static volatile uint32_t g_seq = 1;
static volatile int g_kernel_has_sysvipc = -1; /* -1 unknown, 0 no, 1 yes */

static void zero_bytes(void *ptr, size_t n) {
    volatile uint8_t *p = (volatile uint8_t *)ptr;
    for (size_t i = 0; i < n; i++) {
        p[i] = 0;
    }
}

static void fmt_path_with_prefix(char *buf, const char *prefix, int shmid) {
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

static void fmt_shm_path(char *buf, int shmid) {
    fmt_path_with_prefix(buf, "/dev/shm/.aegis_shm_", shmid);
}

static void fmt_shm_rm_path(char *buf, int shmid) {
    fmt_path_with_prefix(buf, "/dev/shm/.aegis_shm_rm_", shmid);
}

static int count_local_attaches_locked(int shmid) {
    int count = 0;
    for (int i = 0; i < MAX_MAPPINGS; i++) {
        if (g_maps[i].in_use && g_maps[i].shmid == shmid) {
            count++;
        }
    }
    return count;
}

static int probe_kernel_sysvipc(void) {
    int st = __atomic_load_n(&g_kernel_has_sysvipc, __ATOMIC_ACQUIRE);
    if (st >= 0) return st;
    long r = sc3(NR_shmget, IPC_PRIVATE, 4096, IPC_CREAT | 0600);
    if (r == -ENOSYS) {
        __atomic_store_n(&g_kernel_has_sysvipc, 0, __ATOMIC_RELEASE);
        return 0;
    }
    if (r >= 0) {
        sc3(NR_shmctl, r, IPC_RMID, 0);
    }
    __atomic_store_n(&g_kernel_has_sysvipc, 1, __ATOMIC_RELEASE);
    return 1;
}

__attribute__((visibility("default")))
int shmget(int key, size_t size, int shmflg) {
    if (probe_kernel_sysvipc()) {
        long r = sc3(NR_shmget, key, (long)size, shmflg);
        if (r < 0) {
            set_errno((int)(-r));
            return -1;
        }
        return (int)r;
    }

    int mode = (shmflg & 0777);
    if (mode == 0) mode = 0600;

    char path[64];
    int shmid = -1;
    long fd = -1;
    int created = 0;

    if (key == IPC_PRIVATE) {
        if (size == 0) {
            set_errno(EINVAL);
            return -1;
        }
        int pid = (int)sc1(NR_getpid, 0);
        for (int attempt = 0; attempt < 256; attempt++) {
            uint32_t seq = __atomic_fetch_add(&g_seq, 1u, __ATOMIC_RELAXED);
            /* 20-bit sequence + 8-bit pid salt under 0x10000000 private namespace; O_EXCL prevents collisions */
            uint32_t cand = 0x10000000u | (((uint32_t)pid & 0xFFu) << 20) | (seq & 0x0FFFFFu);
            shmid = (int)cand;
            fmt_shm_path(path, shmid);
            fd = sc4(NR_openat, AT_FDCWD, (long)path, O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC, mode);
            if (fd >= 0) {
                created = 1;
                break;
            }
            if (fd != -EEXIST) {
                set_errno((int)(-fd));
                return -1;
            }
        }
        if (fd < 0) {
            set_errno(ENOMEM);
            return -1;
        }
    } else {
        shmid = (int)(0x20000000u | ((uint32_t)key & 0x0FFFFFFFu));
        fmt_shm_path(path, shmid);

        if (shmflg & IPC_CREAT) {
            if (shmflg & IPC_EXCL) {
                fd = sc4(NR_openat, AT_FDCWD, (long)path, O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC, mode);
                if (fd < 0) {
                    set_errno((int)(-fd));
                    return -1;
                }
                created = 1;
            } else {
                fd = sc4(NR_openat, AT_FDCWD, (long)path, O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC, mode);
                if (fd >= 0) {
                    created = 1;
                } else if (fd == -EEXIST) {
                    fd = sc4(NR_openat, AT_FDCWD, (long)path, O_RDWR | O_CLOEXEC, 0);
                    if (fd == -EACCES) {
                        fd = sc4(NR_openat, AT_FDCWD, (long)path, O_RDONLY | O_CLOEXEC, 0);
                    }
                    if (fd < 0) {
                        set_errno((int)(-fd));
                        return -1;
                    }
                    created = 0;
                } else {
                    set_errno((int)(-fd));
                    return -1;
                }
            }
        } else {
            fd = sc4(NR_openat, AT_FDCWD, (long)path, O_RDWR | O_CLOEXEC, 0);
            if (fd == -EACCES) {
                fd = sc4(NR_openat, AT_FDCWD, (long)path, O_RDONLY | O_CLOEXEC, 0);
            }
            if (fd < 0) {
                set_errno((int)(-fd));
                return -1;
            }
            created = 0;
        }
    }

    if (created) {
        if (size == 0) {
            sc1(NR_close, fd);
            sc3(NR_unlinkat, AT_FDCWD, (long)path, 0);
            set_errno(EINVAL);
            return -1;
        }
        /* Enforce requested permissions explicitly even if process umask restricted openat */
        sc2(NR_fchmod, fd, mode);
        long tr = sc2(NR_ftruncate, fd, (long)size);
        if (tr < 0) {
            sc1(NR_close, fd);
            sc3(NR_unlinkat, AT_FDCWD, (long)path, 0);
            set_errno((int)(-tr));
            return -1;
        }
    } else if (size > 0) {
        struct aegis_kstat st;
        zero_bytes(&st, sizeof(st));
        long sr = sc2(NR_fstat, fd, (long)&st);
        if (sr < 0) {
            sc1(NR_close, fd);
            set_errno((int)(-sr));
            return -1;
        }
        if (st.st_size < 0 || (size_t)st.st_size < size) {
            sc1(NR_close, fd);
            set_errno(EINVAL);
            return -1;
        }
    }

    sc1(NR_close, fd);
    return shmid;
}

__attribute__((visibility("default")))
void *shmat(int shmid, const void *shmaddr, int shmflg) {
    if (probe_kernel_sysvipc()) {
        long r = sc3(NR_shmat, shmid, (long)shmaddr, shmflg);
        if (r < 0 && r > -4096) {
            set_errno((int)(-r));
            return MAP_FAILED;
        }
        return (void *)r;
    }

    char path[64];
    char rm_path[64];
    fmt_shm_path(path, shmid);
    fmt_shm_rm_path(rm_path, shmid);

    int open_flags = (shmflg & SHM_RDONLY) ? (O_RDONLY | O_CLOEXEC) : (O_RDWR | O_CLOEXEC);
    long fd = sc4(NR_openat, AT_FDCWD, (long)path, open_flags, 0);
    if (fd == -ENOENT) {
        /* Support deferred IPC_RMID: Xorg / sibling process may shmat() after creator calls IPC_RMID */
        fd = sc4(NR_openat, AT_FDCWD, (long)rm_path, open_flags, 0);
    }
    if (fd < 0) {
        set_errno((fd == -ENOENT) ? EINVAL : (int)(-fd));
        return MAP_FAILED;
    }

    struct aegis_kstat st;
    zero_bytes(&st, sizeof(st));
    long sr = sc2(NR_fstat, fd, (long)&st);
    if (sr < 0) {
        sc1(NR_close, fd);
        set_errno((int)(-sr));
        return MAP_FAILED;
    }
    size_t sz = (st.st_size > 0) ? (size_t)st.st_size : 4096;

    int prot = PROT_READ | ((shmflg & SHM_RDONLY) ? 0 : PROT_WRITE);
    int mflags = MAP_SHARED;
    if (shmaddr != NULL && (shmflg & SHM_REMAP)) {
        mflags |= MAP_FIXED;
    }
    long addr = raw_syscall6(NR_mmap, (long)shmaddr, (long)sz, prot, mflags, fd, 0);
    sc1(NR_close, fd);

    if (addr < 0 && addr > -4096) {
        set_errno((int)(-addr));
        return MAP_FAILED;
    }

    int stored = 0;
    lock_acquire();
    for (int i = 0; i < MAX_MAPPINGS; i++) {
        if (!g_maps[i].in_use) {
            g_maps[i].addr = (void *)addr;
            g_maps[i].len = sz;
            g_maps[i].shmid = shmid;
            g_maps[i].in_use = 1;
            stored = 1;
            break;
        }
    }
    lock_release();

    if (!stored) {
        sc2(NR_munmap, addr, (long)sz);
        set_errno(ENOMEM);
        return MAP_FAILED;
    }
    return (void *)addr;
}

__attribute__((visibility("default")))
int shmdt(const void *shmaddr) {
    if (probe_kernel_sysvipc()) {
        long r = sc1(NR_shmdt, (long)shmaddr);
        if (r < 0) {
            set_errno((int)(-r));
            return -1;
        }
        return 0;
    }

    size_t len = 0;
    int shmid = 0;
    int remaining = 0;

    lock_acquire();
    for (int i = 0; i < MAX_MAPPINGS; i++) {
        if (g_maps[i].in_use && g_maps[i].addr == shmaddr) {
            len = g_maps[i].len;
            shmid = g_maps[i].shmid;
            g_maps[i].in_use = 0;
            g_maps[i].addr = NULL;
            g_maps[i].len = 0;
            g_maps[i].shmid = 0;
            break;
        }
    }
    if (len > 0) {
        remaining = count_local_attaches_locked(shmid);
    }
    lock_release();

    if (len == 0) {
        set_errno(EINVAL);
        return -1;
    }
    long r = sc2(NR_munmap, (long)shmaddr, (long)len);

    /* If this was our last attachment to a deferred-IPC_RMID segment, clean up its rm file.
     * Any other process that already shmat()'d keeps its valid kernel page-cache mapping! */
    if (remaining == 0) {
        char rm_path[64];
        fmt_shm_rm_path(rm_path, shmid);
        sc3(NR_unlinkat, AT_FDCWD, (long)rm_path, 0);
    }

    if (r < 0) {
        set_errno((int)(-r));
        return -1;
    }
    return 0;
}

__attribute__((visibility("default")))
int shmctl(int shmid, int cmd, void *buf) {
    if (probe_kernel_sysvipc()) {
        long r = sc3(NR_shmctl, shmid, cmd, (long)buf);
        if (r < 0) {
            set_errno((int)(-r));
            return -1;
        }
        return (int)r;
    }

    int base_cmd = cmd & ~IPC_64;
    char path[64];
    char rm_path[64];
    fmt_shm_path(path, shmid);
    fmt_shm_rm_path(rm_path, shmid);

    if (base_cmd == IPC_RMID) {
        lock_acquire();
        int local_attaches = count_local_attaches_locked(shmid);
        lock_release();

        if (local_attaches > 0) {
            /* Deferred removal: hide active key name, allow Xorg/peers to shmat() until shmdt() */
            long rn = sc5(NR_renameat2, AT_FDCWD, (long)path, AT_FDCWD, (long)rm_path, 0);
            if (rn == 0) {
                return 0;
            }
            if (rn == -ENOENT) {
                long check_fd = sc4(NR_openat, AT_FDCWD, (long)rm_path, O_RDONLY | O_CLOEXEC, 0);
                if (check_fd >= 0) {
                    sc1(NR_close, check_fd);
                    return 0;
                }
                set_errno(EINVAL);
                return -1;
            }
            set_errno((int)(-rn));
            return -1;
        } else {
            long ur = sc3(NR_unlinkat, AT_FDCWD, (long)path, 0);
            if (ur == -ENOENT) {
                ur = sc3(NR_unlinkat, AT_FDCWD, (long)rm_path, 0);
            }
            if (ur < 0) {
                set_errno((ur == -ENOENT) ? EINVAL : (int)(-ur));
                return -1;
            }
            return 0;
        }
    }

    if (base_cmd == IPC_STAT || base_cmd == SHM_STAT) {
        if (buf == NULL) {
            set_errno(EFAULT);
            return -1;
        }
        int is_rm = 0;
        long fd = sc4(NR_openat, AT_FDCWD, (long)path, O_RDONLY | O_CLOEXEC, 0);
        if (fd == -ENOENT) {
            fd = sc4(NR_openat, AT_FDCWD, (long)rm_path, O_RDONLY | O_CLOEXEC, 0);
            is_rm = 1;
        }
        if (fd < 0) {
            set_errno((fd == -ENOENT) ? EINVAL : (int)(-fd));
            return -1;
        }

        struct aegis_kstat st;
        zero_bytes(&st, sizeof(st));
        long sr = sc2(NR_fstat, fd, (long)&st);
        sc1(NR_close, fd);
        if (sr < 0) {
            set_errno((int)(-sr));
            return -1;
        }

        struct aegis_shmid64_ds *ds = (struct aegis_shmid64_ds *)buf;
        zero_bytes(ds, sizeof(struct aegis_shmid64_ds));

        lock_acquire();
        int local_attaches = count_local_attaches_locked(shmid);
        lock_release();

        ds->shm_perm.key  = ((uint32_t)shmid & 0x20000000u) ? (int32_t)((uint32_t)shmid & 0x0FFFFFFFu) : IPC_PRIVATE;
        ds->shm_perm.uid  = st.st_uid;
        ds->shm_perm.gid  = st.st_gid;
        ds->shm_perm.cuid = st.st_uid;
        ds->shm_perm.cgid = st.st_gid;
        ds->shm_perm.mode = (st.st_mode & 0777u) | (is_rm ? (uint32_t)SHM_DEST : 0u);
        ds->shm_segsz     = (st.st_size > 0) ? (size_t)st.st_size : 0;
        ds->shm_atime     = st.st_atime_sec;
        ds->shm_dtime     = st.st_mtime_sec;
        ds->shm_ctime     = st.st_ctime_sec;
        ds->shm_nattch    = (uint64_t)(local_attaches > 0 ? local_attaches : (is_rm ? 1 : 0));
        return (base_cmd == SHM_STAT) ? shmid : 0;
    }

    if (base_cmd == IPC_SET) {
        if (buf == NULL) {
            set_errno(EFAULT);
            return -1;
        }
        const struct aegis_shmid64_ds *ds = (const struct aegis_shmid64_ds *)buf;
        long fd = sc4(NR_openat, AT_FDCWD, (long)path, O_RDWR | O_CLOEXEC, 0);
        if (fd == -ENOENT) {
            fd = sc4(NR_openat, AT_FDCWD, (long)rm_path, O_RDWR | O_CLOEXEC, 0);
        }
        if (fd < 0) {
            set_errno((fd == -ENOENT) ? EINVAL : (int)(-fd));
            return -1;
        }
        long cr = sc2(NR_fchmod, fd, (long)(ds->shm_perm.mode & 0777u));
        sc1(NR_close, fd);
        if (cr < 0) {
            set_errno((int)(-cr));
            return -1;
        }
        return 0;
    }

    set_errno(EINVAL);
    return -1;
}
