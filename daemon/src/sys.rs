//! Thin OS helpers: clocks, wake-up timers, wakelocks, netlink, randomness.
//! Everything degrades gracefully without root (the shell uid has no
//! CAP_WAKE_ALARM and cannot write /sys/power/wake_lock).

use std::fs::OpenOptions;
use std::io::Write;
use std::net::IpAddr;
use std::os::fd::RawFd;

pub fn unix_now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

/// Seconds since boot, including time spent suspended.
pub fn boottime_s() -> i64 {
    let mut ts = libc::timespec { tv_sec: 0, tv_nsec: 0 };
    unsafe { libc::clock_gettime(libc::CLOCK_BOOTTIME, &mut ts) };
    #[allow(clippy::useless_conversion)] // i32 on armv7
    i64::from(ts.tv_sec)
}

pub fn random_bytes<const N: usize>() -> [u8; N] {
    let mut b = [0u8; N];
    let mut got = 0;
    while got < N {
        let n = unsafe { libc::getrandom(b[got..].as_mut_ptr() as *mut _, N - got, 0) };
        if n <= 0 {
            // Extremely unlikely; fall back to time-based entropy rather than abort.
            let t = boottime_s() as u64 ^ (std::process::id() as u64) << 32;
            for (i, x) in b.iter_mut().enumerate().skip(got) {
                *x = (t >> ((i % 8) * 8)) as u8 ^ (i as u8).wrapping_mul(151);
            }
            break;
        }
        got += n as usize;
    }
    b
}

/// One-shot timer measured on CLOCK_BOOTTIME (counts suspend). As root it is
/// a CLOCK_BOOTTIME_ALARM, which can wake the device; we only arm it for the
/// moment the stream would be considered stale, so in normal operation it
/// never fires at all.
pub struct Timer {
    pub fd: RawFd,
    pub wakes_device: bool,
}

impl Timer {
    pub fn new() -> Timer {
        let fl = libc::TFD_CLOEXEC | libc::TFD_NONBLOCK;
        let fd = unsafe { libc::timerfd_create(libc::CLOCK_BOOTTIME_ALARM, fl) };
        if fd >= 0 {
            return Timer { fd, wakes_device: true };
        }
        let fd = unsafe { libc::timerfd_create(libc::CLOCK_BOOTTIME, fl) };
        Timer { fd, wakes_device: false }
    }

    pub fn arm_in(&self, secs: i64) {
        if self.fd < 0 {
            return;
        }
        let spec = libc::itimerspec {
            it_interval: libc::timespec { tv_sec: 0, tv_nsec: 0 },
            it_value: libc::timespec { tv_sec: secs.max(1) as _, tv_nsec: 0 },
        };
        unsafe { libc::timerfd_settime(self.fd, 0, &spec, std::ptr::null_mut()) };
    }

    pub fn drain(&self) {
        let mut b = [0u8; 8];
        unsafe { libc::read(self.fd, b.as_mut_ptr() as *mut _, 8) };
    }
}

/// Kernel wakelock (root only; a no-op otherwise). Released on drop.
pub struct WakeLock(bool);

impl WakeLock {
    pub fn acquire() -> WakeLock {
        // Auto-expires after 30 s in case we are killed while holding it.
        WakeLock(write_sys("/sys/power/wake_lock", "undertowd 30000000000"))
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
    OpenOptions::new().write(true).open(path).and_then(|mut f| f.write_all(val.as_bytes())).is_ok()
}

/// rtnetlink socket subscribed to link and address changes, so we reconnect
/// the moment the network changes instead of waiting for a timeout.
pub fn netlink_socket() -> Option<RawFd> {
    unsafe {
        let fd = libc::socket(libc::AF_NETLINK, libc::SOCK_RAW | libc::SOCK_CLOEXEC | libc::SOCK_NONBLOCK, libc::NETLINK_ROUTE);
        if fd < 0 {
            return None;
        }
        let mut sa: libc::sockaddr_nl = std::mem::zeroed();
        sa.nl_family = libc::AF_NETLINK as _;
        // Kernel ABI (linux/rtnetlink.h); not exported by libc for every target.
        const RTMGRP_LINK: u32 = 0x1;
        const RTMGRP_IPV4_IFADDR: u32 = 0x10;
        const RTMGRP_IPV6_IFADDR: u32 = 0x100;
        sa.nl_groups = RTMGRP_LINK | RTMGRP_IPV4_IFADDR | RTMGRP_IPV6_IFADDR;
        if libc::bind(fd, &sa as *const _ as *const libc::sockaddr, std::mem::size_of::<libc::sockaddr_nl>() as _) < 0 {
            libc::close(fd);
            return None;
        }
        Some(fd)
    }
}

/// Discard pending netlink messages; we only care that *something* changed.
pub fn drain_fd(fd: RawFd) {
    let mut buf = [0u8; 8192];
    while unsafe { libc::recv(fd, buf.as_mut_ptr() as *mut _, buf.len(), libc::MSG_DONTWAIT) } > 0 {}
}

/// Is `ip` still assigned to some interface that is up?
pub fn local_addr_present(ip: IpAddr) -> bool {
    unsafe {
        let mut ifa: *mut libc::ifaddrs = std::ptr::null_mut();
        if libc::getifaddrs(&mut ifa) != 0 {
            return true; // can't tell; don't force a reconnect
        }
        let mut found = false;
        let mut cur = ifa;
        while !cur.is_null() {
            let a = (*cur).ifa_addr;
            if !a.is_null() && ((*cur).ifa_flags & libc::IFF_UP as u32) != 0 {
                let fam = (*a).sa_family as i32;
                let this = if fam == libc::AF_INET {
                    let s = &*(a as *const libc::sockaddr_in);
                    Some(IpAddr::from(u32::from_be(s.sin_addr.s_addr).to_be_bytes()))
                } else if fam == libc::AF_INET6 {
                    let s = &*(a as *const libc::sockaddr_in6);
                    Some(IpAddr::from(s.sin6_addr.s6_addr))
                } else {
                    None
                };
                if this == Some(ip) {
                    found = true;
                    break;
                }
            }
            cur = (*cur).ifa_next;
        }
        libc::freeifaddrs(ifa);
        found
    }
}
