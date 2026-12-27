//! aegis-init: Minimal static Bionic supervisor/reaper for AegisBox Lane A containers.
//! Runs as UID 60000+inst_id inside the isolated container Mount NS.
//! Reaps orphaned child processes with zero idle polling (blocking waitpid + pause),
//! sets PR_SET_CHILD_SUBREAPER, and handles SIGTERM/SIGINT gracefully.

#[cfg(unix)]
mod unix_impl {
    use std::sync::atomic::{AtomicBool, Ordering};

    static SHUTDOWN: AtomicBool = AtomicBool::new(false);

    extern "C" fn handle_shutdown(_sig: libc::c_int) {
        SHUTDOWN.store(true, Ordering::SeqCst);
    }

    extern "C" fn handle_sigchld(_sig: libc::c_int) {
        // Interrupts pause() cleanly when a reparented child exits; waitpid() reaps in main loop.
    }

    fn install_handler(sig: libc::c_int, handler: extern "C" fn(libc::c_int)) {
        unsafe {
            let mut sa: libc::sigaction = std::mem::zeroed();
            sa.sa_sigaction = handler as *const () as libc::sighandler_t;
            libc::sigemptyset(&mut sa.sa_mask);
            // Explicitly omit SA_RESTART so waitpid()/pause() return EINTR promptly on signal!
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

        // Zero-wakeup blocking reap loop until SIGTERM/SIGINT.
        while !SHUTDOWN.load(Ordering::SeqCst) {
            let mut status: libc::c_int = 0;
            let pid = unsafe { libc::waitpid(-1, &mut status, 0) };
            if pid > 0 {
                continue;
            }
            let err = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
            if err == libc::EINTR {
                continue;
            }
            if err == libc::ECHILD {
                // No children currently exist: sleep with 0 CPU wakeups until SIGCHLD or SIGTERM.
                if !SHUTDOWN.load(Ordering::SeqCst) {
                    unsafe {
                        libc::pause();
                    }
                }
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
