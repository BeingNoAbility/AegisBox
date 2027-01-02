/*
 * libaegis-sysvshm.so — Zero-libc-dependency (DT_NEEDED: none) SysV SHM shim for Android GKI
 * kernels built without CONFIG_SYSVIPC (GKI 5.15 - 6.12+).
 *
 * - Passes through natively if kernel supports SYS_shmget (Tier 2 kernels).
 * - When kernel returns -ENOSYS, emulates shmget/shmat/shmdt/shmctl across processes using
 *   file-backed shared memory in /dev/shm/.aegis_shm_<id> + mmap(MAP_SHARED) so in-container
 *   guest-to-guest SysV SHM workloads (PostgreSQL, Chromium/Electron fallbacks, ALSA dmix,
 *   Python sysv_ipc) share memory cleanly across separate container processes.
 *   (Note: Xlorie runs in the host Mount NS using XShmAttachFd/DRI3, not /dev/shm/.aegis_shm_*.)
 * - Lock-free ABA-free per-process mapping table (zero global spinlock, fork-safe!) and
 *   zero-persistent-FD kernel F_SETLEASE(F_WRLCK) VMA refcount probing for deferred IPC_RMID
 *   and opportunistic GC.
 * - Zero Bionic/glibc/musl DT_NEEDED dependencies, zero global UND symbols (compiled with
 *   -mno-outline-atomics -fno-builtin -Wl,--no-undefined): works identically under Alpine musl,
 *   Debian/Ubuntu glibc, Arch, Fedora, and both 4KB & 16KB page-size kernels.
 */

#include <stddef.h>
#include <stdint.h>

#define EPERM   1
#define ENOENT  2
#define EINTR   4
#define EAGAIN  11
#define ENOMEM  12
#define EACCES  13
#define EFAULT  14
#define EEXIST  17
#define EINVAL  22
#define ENOSPC  28
#define ENOSYS  38

#define O_RDONLY   0
#define O_RDWR     2
#define O_CREAT    0100
#define O_EXCL     0200
#define O_NONBLOCK 04000
#define O_CLOEXEC  02000000
#define AT_FDCWD   (-100)
#define F_OK       0

#define RENAME_NOREPLACE 1

#define LOCK_SH 1
#define LOCK_EX 2
#define LOCK_NB 4
#define LOCK_UN 8

#define F_SETSIG   10
#define F_SETLEASE 1024
#define F_WRLCK    1
#define F_UNLCK    2
#define SIGURG     23

#define DT_UNKNOWN 0
#define DT_REG     8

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

#define AEGIS_SHM_GC_LOCK_PATH "/dev/shm/.aegis_shm_gc.lock"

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

/* Linux syscall numbers, arch-specific open flags & kernel struct stat for aarch64 & x86_64 */
#if defined(__aarch64__)
#define O_DIRECTORY  040000
#define O_NOFOLLOW   0100000

#define NR_fcntl      25
#define NR_flock      32
#define NR_unlinkat   35
#define NR_ftruncate  46
#define NR_faccessat  48
#define NR_fchmod     52
#define NR_openat     56
#define NR_close      57
#define NR_getdents64 61
#define NR_fstat       80
#define NR_sched_yield 124
#define NR_getpid      172
#define NR_shmget     194
#define NR_shmctl     195
#define NR_shmat      196
#define NR_shmdt      197
#define NR_munmap     215
#define NR_mmap       222
#define NR_renameat2  276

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
#define O_DIRECTORY  0200000
#define O_NOFOLLOW   0400000

#define NR_close      3
#define NR_fstat      5
#define NR_mmap       9
#define NR_munmap      11
#define NR_sched_yield 24
#define NR_shmget      29
#define NR_shmat      30
#define NR_shmctl     31
#define NR_getpid     39
#define NR_shmdt      67
#define NR_fcntl      72
#define NR_flock      73
#define NR_ftruncate  77
#define NR_fchmod     91
#define NR_getdents64 217
#define NR_openat     257
#define NR_unlinkat   263
#define NR_faccessat  269
#define NR_renameat2  316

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

/* Exact Linux UAPI 64-bit struct ipc64_perm (48 bytes), shmid64_ds (112 bytes), linux_dirent64 */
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

struct aegis_dirent64 {
    uint64_t d_ino;
    int64_t  d_off;
    uint16_t d_reclen;
    uint8_t  d_type;
    char     d_name[];
};

_Static_assert(sizeof(struct aegis_ipc64_perm) == 48, "ipc64_perm must be 48 bytes");
_Static_assert(sizeof(struct aegis_shmid64_ds) == 112, "shmid64_ds must be 112 bytes");
_Static_assert(offsetof(struct aegis_dirent64, d_reclen) == 16, "linux_dirent64 d_reclen offset");
_Static_assert(offsetof(struct aegis_dirent64, d_type) == 18, "linux_dirent64 d_type offset");
_Static_assert(offsetof(struct aegis_dirent64, d_name) == 19, "linux_dirent64 d_name offset");

/* Lock-free ABA-free per-process mapping table (zero global spinlock; 100% fork-safe!).
 * Slot state is encoded directly in `addr`:
 *   0       = FREE
 *   1       = RESERVED (in-flight shmat insert or shmdt/SHM_REMAP eviction)
 *   >= 4096 = LIVE (page-aligned mmap virtual address)
 * Built with -mno-outline-atomics on aarch64 so zero compiler-rt helper calls are emitted. */
#define MAX_MAPPINGS  2048
#define SLOT_FREE     ((uintptr_t)0)
#define SLOT_RESERVED ((uintptr_t)1)
#define SLOT_MIN_ADDR ((uintptr_t)4096)

struct shm_map_entry {
    uintptr_t addr;
    size_t    len;
    int       shmid;
};

static struct shm_map_entry g_maps[MAX_MAPPINGS];
static volatile uint32_t g_seq = 1;
static volatile uint32_t g_gc_tick = 0;
static volatile int g_kernel_has_sysvipc = -1; /* -1 unknown, 0 no, 1 yes */

static void zero_bytes(void *ptr, size_t n) {
    volatile uint8_t *p = (volatile uint8_t *)ptr;
    for (size_t i = 0; i < n; i++) {
        p[i] = 0;
    }
}

static int str_starts_with(const char *s, const char *prefix) {
    while (*prefix) {
        if (*s != *prefix) return 0;
        s++;
        prefix++;
    }
    return 1;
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

static int count_local_attaches(int shmid) {
    int count = 0;
    for (int i = 0; i < MAX_MAPPINGS; i++) {
        uintptr_t a = __atomic_load_n(&g_maps[i].addr, __ATOMIC_ACQUIRE);
        if (a >= SLOT_MIN_ADDR) {
            int id = __atomic_load_n(&g_maps[i].shmid, __ATOMIC_RELAXED);
            __atomic_thread_fence(__ATOMIC_ACQUIRE);
            if (id == shmid && __atomic_load_n(&g_maps[i].addr, __ATOMIC_ACQUIRE) == a) {
                count++;
            }
        }
    }
    return count;
}

/* Short-lived GC serialization lock on pre-created root:root 0644 /dev/shm/.aegis_shm_gc.lock.
 * Never passes O_CREAT (safe under fs.protected_regular=2 and sticky /dev/shm).
 * On non-blocking LOCK_NB calls, performs up to 4 bounded sched_yield retries on -EAGAIN to
 * drain concurrent 3us shmdt()/IPC_RMID overlap while remaining 100% SIGSTOP/freeze-safe. */
static long gc_lock_open_and_acquire(int lock_op) {
    long fd = sc4(NR_openat, AT_FDCWD, (long)AEGIS_SHM_GC_LOCK_PATH,
                  O_RDONLY | O_NOFOLLOW | O_CLOEXEC, 0);
    if (fd < 0) {
        return fd; /* Preserve -ENOENT (standalone fallback) vs transient -EACCES/-EMFILE */
    }
    int max_tries = (lock_op & LOCK_NB) ? 5 : 1;
    long r = -EAGAIN;
    for (int attempt = 0; attempt < max_tries; attempt++) {
        do {
            r = sc2(NR_flock, fd, (long)lock_op);
        } while (r == -EINTR);
        if (r == 0 || r != -EAGAIN || attempt + 1 >= max_tries) {
            break;
        }
        sc1(NR_sched_yield, 0);
    }
    if (r < 0) {
        sc1(NR_close, fd);
        return r; /* Preserves -EAGAIN / -EWOULDBLOCK on LOCK_NB contention */
    }
    return fd;
}

static void gc_lock_release_and_close(long fd) {
    if (fd >= 0) {
        /* MANDATORY INVARIANT (#631): Always execute explicit LOCK_UN BEFORE close()!
         * If a sibling thread fork()s without exec() while this FD is open, O_CLOEXEC does
         * not close the child's dup; explicit LOCK_UN releases the shared OFD flock immediately. */
        long r;
        do {
            r = sc2(NR_flock, fd, LOCK_UN);
        } while (r == -EINTR);
        sc1(NR_close, fd);
    }
}

enum attach_probe_res {
    PROBE_UNATTACHED = 0,
    PROBE_ATTACHED   = 1,
    PROBE_UNKNOWN    = 2
};

/* Layer 1 zero-persistent-FD kernel VMA refcount probe using F_SETLEASE(F_WRLCK).
 * Returns PROBE_ATTACHED (-EAGAIN) if any O_RDWR or SHM_RDONLY MAP_SHARED VMA (or open FD)
 * is alive anywhere in the container, PROBE_UNATTACHED (0 or -ENOENT) if genuinely unattached,
 * and PROBE_UNKNOWN on cross-UID -EACCES / disabled leases (fail-safe: NEVER unlink!). */
static enum attach_probe_res probe_segment_attached_impl(
    const char *path,
    int hold_gc_ex,
    int unlink_if_free
) {
    long gc_fd = -1;
    if (hold_gc_ex) {
        gc_fd = gc_lock_open_and_acquire(LOCK_EX | LOCK_NB);
        if (gc_fd == -EAGAIN) {
            /* Concurrent shmat()/IPC_STAT holds LOCK_SH: fail-safe as attached, never unlink */
            return PROBE_ATTACHED;
        }
        if (gc_fd < 0 && gc_fd != -ENOENT) {
            /* Transient open/flock error (-EACCES/-EMFILE/-ENOLCK): fail-safe, never unlink */
            return PROBE_UNKNOWN;
        }
    }

    long pfd = sc4(NR_openat, AT_FDCWD, (long)path,
                   O_RDONLY | O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK, 0);
    if (pfd == -EACCES) {
        pfd = sc4(NR_openat, AT_FDCWD, (long)path,
                  O_RDWR | O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK, 0);
    }
    if (pfd == -ENOENT) {
        gc_lock_release_and_close(gc_fd);
        return PROBE_UNATTACHED;
    }
    if (pfd == -EAGAIN) {
        gc_lock_release_and_close(gc_fd);
        return PROBE_ATTACHED;
    }
    if (pfd < 0) {
        gc_lock_release_and_close(gc_fd);
        return PROBE_UNKNOWN;
    }

    /* Defense-in-depth: redirect lease-break signal away from default-Term SIGIO */
    sc3(NR_fcntl, pfd, F_SETSIG, SIGURG);
    long lr = sc3(NR_fcntl, pfd, F_SETLEASE, F_WRLCK);
    if (lr == 0) {
        sc3(NR_fcntl, pfd, F_SETLEASE, F_UNLCK);
        sc1(NR_close, pfd);
        if (unlink_if_free) {
            /* Unlink WHILE STILL HOLDING gc_lock LOCK_EX to close probe -> unlink TOCTOU */
            sc3(NR_unlinkat, AT_FDCWD, (long)path, 0);
        }
        gc_lock_release_and_close(gc_fd);
        return PROBE_UNATTACHED;
    }

    sc1(NR_close, pfd);
    gc_lock_release_and_close(gc_fd);
    return (lr == -EAGAIN) ? PROBE_ATTACHED : PROBE_UNKNOWN;
}

static enum attach_probe_res probe_segment_attached(const char *path, int hold_gc_ex) {
    return probe_segment_attached_impl(path, hold_gc_ex, 0);
}

static enum attach_probe_res probe_and_maybe_unlink_rm(const char *rm_path) {
    return probe_segment_attached_impl(rm_path, 1, 1);
}

/* Bounded opportunistic GC of orphaned deferred-IPC_RMID (.aegis_shm_rm_*) segments in /dev/shm.
 * Counts `probed` strictly on .aegis_shm_rm_* entries (paired with a 4096 total-dentry cap) so
 * active segments never starve orphan cleanup. Never touches active segments or .aegis_shm_gc.lock. */
static void gc_sweep_rm_segments(int max_rm_probes) {
    if (max_rm_probes <= 0) return;

    long dirfd = sc4(NR_openat, AT_FDCWD, (long)"/dev/shm",
                     O_RDONLY | O_DIRECTORY | O_CLOEXEC, 0);
    if (dirfd < 0) return;

    /* Small 2 KB stack buffer stays safe inside musl threads with 128 KB stacks */
    uint8_t dent_buf[2048];
    int probed = 0;
    int total_seen = 0;

    while (probed < max_rm_probes && total_seen < 4096) {
        long nread = sc3(NR_getdents64, dirfd, (long)dent_buf, (long)sizeof(dent_buf));
        if (nread <= 0) break;

        long pos = 0;
        while (pos + 20 <= nread && probed < max_rm_probes && total_seen < 4096) {
            const uint8_t *raw = dent_buf + pos;
            uint16_t reclen = (uint16_t)raw[16] | ((uint16_t)raw[17] << 8);
            if (reclen < 20 || pos + (long)reclen > nread) break;

            uint8_t dtype = raw[18];
            const char *name = (const char *)(raw + 19);
            size_t max_name = (size_t)reclen - 19;
            size_t nlen = 0;
            while (nlen < max_name && name[nlen] != '\0') {
                nlen++;
            }
            total_seen++;

            if (nlen < max_name &&
                (dtype == DT_REG || dtype == DT_UNKNOWN) &&
                str_starts_with(name, ".aegis_shm_rm_")) {
                probed++;
                char full_path[64];
                const char *dir = "/dev/shm/";
                const size_t dlen = 9;
                if (dlen + nlen + 1 <= sizeof(full_path)) {
                    for (size_t k = 0; k < dlen; k++) full_path[k] = dir[k];
                    for (size_t k = 0; k < nlen; k++) full_path[dlen + k] = name[k];
                    full_path[dlen + nlen] = '\0';
                    probe_and_maybe_unlink_rm(full_path);
                }
            }
            pos += (long)reclen;
        }
    }
    sc1(NR_close, dirfd);
}

static long open_existing_shm_fd(const char *path) {
    long fd = sc4(NR_openat, AT_FDCWD, (long)path, O_RDWR | O_NOFOLLOW | O_CLOEXEC, 0);
    if (fd == -EACCES) {
        fd = sc4(NR_openat, AT_FDCWD, (long)path, O_RDONLY | O_NOFOLLOW | O_CLOEXEC, 0);
    }
    return fd;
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

    if ((__atomic_fetch_add(&g_gc_tick, 1u, __ATOMIC_RELAXED) & 15u) == 15u) {
        gc_sweep_rm_segments(64);
    }

    int mode = (shmflg & 0777);
    if (mode == 0) mode = 0600;

    char path[64];
    char rm_path[64];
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
            fmt_shm_rm_path(rm_path, shmid);
            if (sc3(NR_faccessat, AT_FDCWD, (long)rm_path, F_OK) != -ENOENT) {
                /* Avoid colliding with a live deferred-IPC_RMID segment sharing this candidate ID */
                continue;
            }
            fmt_shm_path(path, shmid);
            fd = sc4(NR_openat, AT_FDCWD, (long)path,
                     O_RDWR | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, mode);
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
            fd = sc4(NR_openat, AT_FDCWD, (long)path,
                     O_RDWR | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, mode);
            if (fd >= 0) {
                created = 1;
            } else if (!(shmflg & IPC_EXCL) && fd == -EEXIST) {
                fd = open_existing_shm_fd(path);
                if (fd < 0) {
                    set_errno((int)(-fd));
                    return -1;
                }
            } else {
                set_errno((int)(-fd));
                return -1;
            }
        } else {
            fd = open_existing_shm_fd(path);
            if (fd < 0) {
                set_errno((int)(-fd));
                return -1;
            }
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
        if (tr == -ENOSPC) {
            gc_sweep_rm_segments(512);
            tr = sc2(NR_ftruncate, fd, (long)size);
        }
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

    /* Lockless fast path for active .aegis_shm_<id> (GC never unlinks active files, and our open
     * fd immediately blocks Layer 1 F_SETLEASE if IPC_RMID renames concurrently). Only acquire
     * blocking LOCK_SH on the rare deferred-IPC_RMID (.aegis_shm_rm_<id>) fallback path. */
    int open_flags = (shmflg & SHM_RDONLY)
                         ? (O_RDONLY | O_NOFOLLOW | O_CLOEXEC)
                         : (O_RDWR | O_NOFOLLOW | O_CLOEXEC);
    long gc_fd = -1;
    long fd = sc4(NR_openat, AT_FDCWD, (long)path, open_flags, 0);
    if (fd == -ENOENT) {
        gc_fd = gc_lock_open_and_acquire(LOCK_SH);
        fd = sc4(NR_openat, AT_FDCWD, (long)rm_path, open_flags, 0);
    }
    if (fd < 0) {
        gc_lock_release_and_close(gc_fd);
        set_errno((fd == -ENOENT) ? EINVAL : (int)(-fd));
        return MAP_FAILED;
    }

    struct aegis_kstat st;
    zero_bytes(&st, sizeof(st));
    long sr = sc2(NR_fstat, fd, (long)&st);
    if (sr < 0) {
        sc1(NR_close, fd);
        gc_lock_release_and_close(gc_fd);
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
    gc_lock_release_and_close(gc_fd);

    if (addr < 0 && addr > -4096) {
        set_errno((int)(-addr));
        return MAP_FAILED;
    }

    uintptr_t mapped = (uintptr_t)addr;
    if (mapped < SLOT_MIN_ADDR) {
        sc2(NR_munmap, addr, (long)sz);
        set_errno(ENOMEM);
        return MAP_FAILED;
    }

    /* On SHM_REMAP, mmap(MAP_FIXED) atomically replaced any previous mapping at `mapped`:
     * evict any stale g_maps entry without calling munmap() on the freshly installed VMA. */
    if ((shmflg & SHM_REMAP) && shmaddr != NULL) {
        for (int j = 0; j < MAX_MAPPINGS; j++) {
            if (__atomic_load_n(&g_maps[j].addr, __ATOMIC_RELAXED) == mapped) {
                uintptr_t expected = mapped;
                if (__atomic_compare_exchange_n(
                        &g_maps[j].addr, &expected, SLOT_RESERVED, 0,
                        __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) {
                    int old_shmid = __atomic_load_n(&g_maps[j].shmid, __ATOMIC_RELAXED);
                    __atomic_store_n(&g_maps[j].len, 0, __ATOMIC_RELAXED);
                    __atomic_store_n(&g_maps[j].shmid, 0, __ATOMIC_RELAXED);
                    __atomic_store_n(&g_maps[j].addr, SLOT_FREE, __ATOMIC_RELEASE);
                    if (old_shmid != 0 && old_shmid != shmid &&
                        count_local_attaches(old_shmid) == 0) {
                        char old_rm[64];
                        fmt_shm_rm_path(old_rm, old_shmid);
                        probe_and_maybe_unlink_rm(old_rm);
                    }
                }
            }
        }
    }

    int stored = 0;
    for (int i = 0; i < MAX_MAPPINGS; i++) {
        if (__atomic_load_n(&g_maps[i].addr, __ATOMIC_RELAXED) == SLOT_FREE) {
            uintptr_t expected = SLOT_FREE;
            if (__atomic_compare_exchange_n(
                    &g_maps[i].addr, &expected, SLOT_RESERVED, 0,
                    __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) {
                __atomic_store_n(&g_maps[i].len, sz, __ATOMIC_RELAXED);
                __atomic_store_n(&g_maps[i].shmid, shmid, __ATOMIC_RELAXED);
                __atomic_store_n(&g_maps[i].addr, mapped, __ATOMIC_RELEASE);
                stored = 1;
                break;
            }
        }
    }

    if (!stored) {
        sc2(NR_munmap, addr, (long)sz);
        set_errno(ENOMEM);
        return MAP_FAILED;
    }
    return (void *)mapped;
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

    uintptr_t target = (uintptr_t)shmaddr;
    if (target < SLOT_MIN_ADDR) {
        set_errno(EINVAL);
        return -1;
    }

    size_t len = 0;
    int shmid = 0;
    int slot = -1;

    for (int i = 0; i < MAX_MAPPINGS; i++) {
        if (__atomic_load_n(&g_maps[i].addr, __ATOMIC_RELAXED) == target) {
            uintptr_t expected = target;
            if (__atomic_compare_exchange_n(
                    &g_maps[i].addr, &expected, SLOT_RESERVED, 0,
                    __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) {
                len = __atomic_load_n(&g_maps[i].len, __ATOMIC_RELAXED);
                shmid = __atomic_load_n(&g_maps[i].shmid, __ATOMIC_RELAXED);
                __atomic_store_n(&g_maps[i].len, 0, __ATOMIC_RELAXED);
                __atomic_store_n(&g_maps[i].shmid, 0, __ATOMIC_RELAXED);
                slot = i;
                break;
            }
        }
    }

    if (slot < 0 || len == 0) {
        if (slot >= 0) {
            __atomic_store_n(&g_maps[slot].addr, SLOT_FREE, __ATOMIC_RELEASE);
        }
        set_errno(EINVAL);
        return -1;
    }

    /* Call munmap() BEFORE releasing slot (1 -> 0) so the kernel cannot recycle `target` into
     * a concurrent shmat() while this slot transitions, and so __fput() synchronously drops
     * the VMA file refcount before F_SETLEASE(F_WRLCK) runs below. */
    long r = sc2(NR_munmap, (long)target, (long)len);
    __atomic_store_n(&g_maps[slot].addr, SLOT_FREE, __ATOMIC_RELEASE);

    if (count_local_attaches(shmid) == 0) {
        char rm_path[64];
        fmt_shm_rm_path(rm_path, shmid);
        probe_and_maybe_unlink_rm(rm_path);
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
        /* Always attempt atomic hide path -> rm_path via RENAME_NOREPLACE first so active keys
         * leave the namespace immediately while live peer VMAs / deferred shmat() remain valid. */
        long rn = sc5(NR_renameat2, AT_FDCWD, (long)path, AT_FDCWD, (long)rm_path, RENAME_NOREPLACE);
        if (rn == -EEXIST) {
            /* An older deferred-IPC_RMID segment occupies rm_path (reused named key): reap it if
             * unattached and retry once before falling back to direct unlink of the newer path. */
            if (probe_and_maybe_unlink_rm(rm_path) == PROBE_UNATTACHED) {
                rn = sc5(NR_renameat2, AT_FDCWD, (long)path, AT_FDCWD, (long)rm_path, RENAME_NOREPLACE);
            }
            if (rn == -EEXIST) {
                long ur = sc3(NR_unlinkat, AT_FDCWD, (long)path, 0);
                if (ur < 0 && ur != -ENOENT) {
                    set_errno((int)(-ur));
                    return -1;
                }
                return 0;
            }
        }
        if (rn == -ENOENT) {
            if (sc3(NR_faccessat, AT_FDCWD, (long)rm_path, F_OK) != 0) {
                set_errno(EINVAL);
                return -1;
            }
            /* Already marked for deferred removal; fall through to probe-and-unlink if free */
        } else if (rn < 0) {
            set_errno((int)(-rn));
            return -1;
        }

        if (count_local_attaches(shmid) == 0) {
            probe_and_maybe_unlink_rm(rm_path);
        }
        return 0;
    }

    if (base_cmd == IPC_STAT || base_cmd == SHM_STAT) {
        if (buf == NULL) {
            set_errno(EFAULT);
            return -1;
        }

        long gc_fd = -1;
        int is_rm = 0;
        const char *stat_path = path;
        long fd = sc4(NR_openat, AT_FDCWD, (long)path, O_RDONLY | O_NOFOLLOW | O_CLOEXEC, 0);
        if (fd == -ENOENT) {
            gc_fd = gc_lock_open_and_acquire(LOCK_SH);
            fd = sc4(NR_openat, AT_FDCWD, (long)rm_path, O_RDONLY | O_NOFOLLOW | O_CLOEXEC, 0);
            is_rm = 1;
            stat_path = rm_path;
        }
        if (fd < 0) {
            gc_lock_release_and_close(gc_fd);
            set_errno((fd == -ENOENT) ? EINVAL : (int)(-fd));
            return -1;
        }

        struct aegis_kstat st;
        zero_bytes(&st, sizeof(st));
        long sr = sc2(NR_fstat, fd, (long)&st);
        sc1(NR_close, fd);
        gc_lock_release_and_close(gc_fd);
        if (sr < 0) {
            set_errno((int)(-sr));
            return -1;
        }

        int local_attaches = count_local_attaches(shmid);
        uint64_t nattch = (uint64_t)local_attaches;
        if (local_attaches == 0) {
            /* Probe F_SETLEASE(F_WRLCK) under LOCK_EX|LOCK_NB without unlinking so a concurrent
             * shmat() holding LOCK_SH immediately reads as PROBE_ATTACHED without lease contention. */
            enum attach_probe_res pr = probe_segment_attached(stat_path, 1);
            if (pr == PROBE_ATTACHED) {
                nattch = 1;
            } else if (pr == PROBE_UNATTACHED) {
                nattch = 0;
            } else {
                nattch = is_rm ? 1 : 0;
            }
        }

        struct aegis_shmid64_ds *ds = (struct aegis_shmid64_ds *)buf;
        zero_bytes(ds, sizeof(struct aegis_shmid64_ds));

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
        ds->shm_nattch    = nattch;
        return (base_cmd == SHM_STAT) ? shmid : 0;
    }

    if (base_cmd == IPC_SET) {
        if (buf == NULL) {
            set_errno(EFAULT);
            return -1;
        }
        const struct aegis_shmid64_ds *ds = (const struct aegis_shmid64_ds *)buf;
        long gc_fd = -1;
        long fd = sc4(NR_openat, AT_FDCWD, (long)path, O_RDWR | O_NOFOLLOW | O_CLOEXEC, 0);
        if (fd == -ENOENT) {
            gc_fd = gc_lock_open_and_acquire(LOCK_SH);
            fd = sc4(NR_openat, AT_FDCWD, (long)rm_path, O_RDWR | O_NOFOLLOW | O_CLOEXEC, 0);
        }
        if (fd < 0) {
            gc_lock_release_and_close(gc_fd);
            set_errno((fd == -ENOENT) ? EINVAL : (int)(-fd));
            return -1;
        }
        long cr = sc2(NR_fchmod, fd, (long)(ds->shm_perm.mode & 0777u));
        sc1(NR_close, fd);
        gc_lock_release_and_close(gc_fd);
        if (cr < 0) {
            set_errno((int)(-cr));
            return -1;
        }
        return 0;
    }

    set_errno(EINVAL);
    return -1;
}
