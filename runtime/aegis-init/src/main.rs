//! aegis-init: Minimal static musl supervisor/reaper for AegisBox Lane A containers.
//! Runs as UID 60000+inst_id inside the isolated container Mount NS.
//! Reaps child processes, sets PR_SET_CHILD_SUBREAPER, and handles SIGTERM/SIGINT gracefully.

#[cfg(unix)]
mod unix_impl {
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::thread;
    use std::time::Duration;

    static SHUTDOWN: AtomicBool = AtomicBool::new(false);

    extern "C" fn handle_signal(_sig: libc::c_int) {
        SHUTDOWN.store(true, Ordering::SeqCst);
    }

    pub fn run() -> i32 {
        unsafe {
            // Become subreaper so orphaned container processes reparent here even without PID_NS.
            let _ = libc::prctl(libc::PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0);
            libc::signal(libc::SIGTERM, handle_signal as *const () as libc::sighandler_t);
            libc::signal(libc::SIGINT, handle_signal as *const () as libc::sighandler_t);
            libc::signal(libc::SIGCHLD, libc::SIG_DFL);
        }

        // Write sentinel ready file in /run/aegis/init.ready (best effort).
        let _ = std::fs::write("/run/aegis/init.ready", format!("{}\n", std::process::id()));

        // Main reap loop until SIGTERM.
        while !SHUTDOWN.load(Ordering::SeqCst) {
            let mut status: libc::c_int = 0;
            loop {
                let pid = unsafe { libc::waitpid(-1, &mut status, libc::WNOHANG) };
                if pid <= 0 {
                    break;
                }
            }
            thread::sleep(Duration::from_millis(200));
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
