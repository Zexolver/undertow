//! Clocks, wake-up timers and wakelocks. Everything degrades gracefully when
//! not running as root (shell uid has no CAP_WAKE_ALARM and cannot write
//! /sys/power/wake_lock).

use std::fs::OpenOptions;
use std::io::Write;

pub fn unix_now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

/// Seconds since boot, including time spent suspended.
pub fn boottime_s() -> i64 {
    let mut ts = libc::timespec {
        tv_sec: 0,
        tv_nsec: 0,
    };
    unsafe { libc::clock_gettime(libc::CLOCK_BOOTTIME, &mut ts) };
    #[allow(clippy::useless_conversion)] // i32 on armv7
    i64::from(ts.tv_sec)
}

/// Periodic timer. As root it uses CLOCK_BOOTTIME_ALARM, which wakes the
/// device from suspend; otherwise CLOCK_BOOTTIME, which only fires while awake
/// (but still counts suspended time, so the staleness check stays correct).
pub struct Timer {
    fd: libc::c_int,
    period: u64,
}

impl Timer {
    pub fn new(period_s: u64) -> Timer {
        let mut fd = unsafe { libc::timerfd_create(libc::CLOCK_BOOTTIME_ALARM, libc::TFD_CLOEXEC) };
        if fd < 0 {
            fd = unsafe { libc::timerfd_create(libc::CLOCK_BOOTTIME, libc::TFD_CLOEXEC) };
        }
        if fd >= 0 {
            let spec = libc::itimerspec {
                it_interval: libc::timespec {
                    tv_sec: period_s as _,
                    tv_nsec: 0,
                },
                it_value: libc::timespec {
                    tv_sec: period_s as _,
                    tv_nsec: 0,
                },
            };
            unsafe { libc::timerfd_settime(fd, 0, &spec, std::ptr::null_mut()) };
        }
        Timer {
            fd,
            period: period_s,
        }
    }

    pub fn wait(&self) {
        if self.fd < 0 {
            std::thread::sleep(std::time::Duration::from_secs(self.period));
            return;
        }
        let mut buf = [0u8; 8];
        let n = unsafe { libc::read(self.fd, buf.as_mut_ptr() as *mut _, 8) };
        if n != 8 {
            std::thread::sleep(std::time::Duration::from_secs(self.period));
        }
        // A wake-up alarm only guarantees the CPU is up while the event is
        // pending; hold a short wakelock so the staleness check can run.
        let _wl = WakeLock::acquire();
    }
}

/// Kernel wakelock (root only; silently a no-op otherwise).
pub struct WakeLock(bool);

impl WakeLock {
    pub fn acquire() -> WakeLock {
        WakeLock(write_sys("/sys/power/wake_lock", "undertowd 10000000000"))
    }
}

impl Drop for WakeLock {
    fn drop(&mut self) {
        if self.0 {
            write_sys("/sys/power/wake_unlock", "undertowd");
        }
    }
}

fn write_sys(path: &str, val: &str) -> bool {
    OpenOptions::new()
        .write(true)
        .open(path)
        .and_then(|mut f| f.write_all(val.as_bytes()))
        .is_ok()
}
