//! aegis-init: Minimal static Bionic supervisor/reaper for AegisBox Lane A containers.
//! Runs as UID 60000+inst_id inside the isolated container Mount NS.
//! Reaps orphaned child processes with zero idle polling (atomic sigsuspend + WNOHANG reap),
//! sets PR_SET_CHILD_SUBREAPER, and handles SIGTERM/SIGINT cleanly without lost-signal races.

#[cfg(unix)]
mod unix_impl {
    use std::sync::atomic::{AtomicBool, Ordering};

    static SHUTDOWN: AtomicBool = AtomicBool::new(false);

    extern "C" fn handle_shutdown(_sig: libc::c_int) {
        SHUTDOWN.store(true, Ordering::SeqCst);
    }

    extern "C" fn handle_sigchld(_sig: libc::c_int) {
        // Wakes sigsuspend() cleanly when a reparented child exits.
    }

    fn install_handler(sig: libc::c_int, handler: extern "C" fn(libc::c_int)) {
        unsafe {
            let mut sa: libc::sigaction = std::mem::zeroed();
            sa.sa_sigaction = handler as *const () as libc::sighandler_t;
            libc::sigemptyset(&mut sa.sa_mask);
            sa.sa_flags = 0;
            let _ = libc::sigaction(sig, &sa, std::ptr::null_mut());
        }
    }

    pub fn run() -> i32 {
        unsafe {
            // Become subreaper so orphaned container processes reparent here even without PID_NS.
            let _ = libc::prctl(libc::PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0);
        }
        install_handler(libc::SIGTERM, handle_shutdown);
        install_handler(libc::SIGINT, handle_shutdown);
        install_handler(libc::SIGCHLD, handle_sigchld);

        // Write sentinel ready file in /run/aegis/init.ready (pre-owned by lane_a_uid).
        let _ = std::fs::write("/run/aegis/init.ready", format!("{}\n", std::process::id()));

        // Block SIGTERM/SIGINT/SIGCHLD and use atomic sigsuspend() so no signal can be lost between check & sleep!
        let mut block_mask: libc::sigset_t = unsafe { std::mem::zeroed() };
        let mut empty_mask: libc::sigset_t = unsafe { std::mem::zeroed() };
        unsafe {
            libc::sigemptyset(&mut block_mask);
            libc::sigemptyset(&mut empty_mask);
            libc::sigaddset(&mut block_mask, libc::SIGTERM);
            libc::sigaddset(&mut block_mask, libc::SIGINT);
            libc::sigaddset(&mut block_mask, libc::SIGCHLD);
            let _ = libc::sigprocmask(libc::SIG_BLOCK, &block_mask, std::ptr::null_mut());
        }

        // Zero-wakeup race-free reap loop until SIGTERM/SIGINT.
        while !SHUTDOWN.load(Ordering::SeqCst) {
            loop {
                let mut status: libc::c_int = 0;
                let pid = unsafe { libc::waitpid(-1, &mut status, libc::WNOHANG) };
                if pid <= 0 {
                    break;
                }
            }
            if SHUTDOWN.load(Ordering::SeqCst) {
                break;
            }
            unsafe {
                // Atomically unblocks SIGTERM/SIGINT/SIGCHLD and sleeps with 0 wakeups until one arrives
                let _ = libc::sigsuspend(&empty_mask);
            }
        }

        // Forward SIGTERM to our own process group on shutdown (safe: Lane A is setsid + UID 60000+id).
        unsafe {
            let _ = libc::kill(0, libc::SIGTERM);
        }
        0
    }
}

fn main() {
    #[cfg(unix)]
    std::process::exit(unix_impl::run());
    #[cfg(not(unix))]
    {
        eprintln!("aegis-init is Linux-only");
        std::process::exit(1);
    }
}
