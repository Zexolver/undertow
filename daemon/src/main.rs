//! undertowd — the privileged half of Undertow.
//!
//! Runs as shell (uid 2000, via any Shizuku-compatible server) or root. Its
//! uid is below 10000, so Doze's network firewall and the cached-app freezer
//! don't apply: the Undertow app never needs to stay alive.
//!
//! One thread, one poll() loop, no periodic wake-ups of its own:
//!   * push socket   — Mozilla autopush (WebSocket) or ntfy (JSON stream)
//!   * netlink       — reconnect immediately when the network changes
//!   * timerfd       — staleness watchdog; as root a wake-up alarm that is
//!     re-armed on every packet, so it only fires if the
//!     stream has really gone quiet
//!   * control socket — 127.0.0.1, secret-authenticated, used by the app
//!
//! On a push: temp-allowlist the target app (as Play Services does for FCM),
//! then one explicit broadcast to Undertow, which hands the encrypted payload
//! to the app as a UnifiedPush MESSAGE.

mod net;
mod sys;
mod transport;

use base64::Engine;
use base64::engine::general_purpose::STANDARD as B64;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::os::fd::AsRawFd;
use std::process::Command;
use std::time::{Duration, Instant};
use transport::{Autopush, Chan, Chans, Event, Ntfy, Transport};

const AUTOPUSH_DEFAULT: &str = "wss://push.services.mozilla.com/";
/// Mozilla pings an idle connection only once (after 300 s), so after this
/// much silence we send our own ping rather than assume the link is dead.
const AUTOPUSH_STALE_S: i64 = 900;
/// How long a liveness probe may go unanswered before we reconnect.
const PROBE_WAIT_S: i64 = 15;

struct Config {
    forward: String,
    allowlist_ms: u64,
    cmd: String,
    dry_run: bool,
    secret: Option<String>,
}

fn usage() -> ! {
    eprintln!(
        "usage: undertowd --forward PKG/CLS [--transport autopush|ntfy] [--server URL]\n\
         \t[--chan ID,PKG[,VAPID[,new]]]... [--uaid UAID] [--since MSGID] [--stale-s N]\n\
         \t[--allowlist-ms N] [--ctl-port N] [--cmd PATH] [--dry-run]\n\
         env: UNDERTOW_SECRET (control socket), UNDERTOW_AUTH (ntfy Authorization)"
    );
    std::process::exit(2)
}

static VERBOSE: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

pub fn verbose() -> bool {
    VERBOSE.load(std::sync::atomic::Ordering::Relaxed)
}

pub fn log(msg: &str) {
    eprintln!("[{}] {msg}", sys::unix_now());
}

fn valid_id(s: &str) -> bool {
    !s.is_empty() && s.len() <= 64 && s.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

fn valid_pkg(s: &str) -> bool {
    !s.is_empty() && s.len() <= 255 && s.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'.')
}

struct Daemon {
    cfg: Config,
    chans: Chans,
    tr: Transport,
    conn: Option<net::Conn>,
    last_rx: i64,
    /// When a liveness probe was sent and not yet answered.
    probe_sent: Option<i64>,
    connected_at: i64,
    started: i64,
    retry_at: Option<Instant>,
    backoff: u64,
    last_err: String,
    timer: sys::Timer,
    netlink: Option<i32>,
    listener: Option<TcpListener>,
    can_wakelock: bool,
    /// Package -> when its temp allowlist entry expires (Instant).
    allowlisted: std::collections::HashMap<String, Instant>,
}

impl Daemon {
    /// `cmd deviceidle tempwhitelist` takes one package per call. Skip the
    /// call while the previous entry still has at least half its time left.
    fn allowlist(&mut self, pkg: &str) {
        let dur = Duration::from_millis(self.cfg.allowlist_ms);
        let now = Instant::now();
        if self.allowlisted.get(pkg).is_some_and(|&exp| exp > now + dur / 2) {
            return;
        }
        let ms = self.cfg.allowlist_ms.to_string();
        if self.run_cmd(&["deviceidle", "tempwhitelist", "-d", &ms, pkg]) {
            self.allowlisted.insert(pkg.to_string(), now + dur);
        }
    }

    fn run_cmd(&self, args: &[&str]) -> bool {
        if self.cfg.dry_run {
            println!("CMD {}", args.join(" "));
            return true;
        }
        match Command::new(&self.cfg.cmd).args(args).output() {
            Ok(o) if o.status.success() => true,
            Ok(o) => {
                log(&format!("cmd {:?} failed: {}", args.first(), String::from_utf8_lossy(&o.stderr).trim()));
                false
            }
            Err(e) => {
                log(&format!("cannot run {}: {e}", self.cfg.cmd));
                false
            }
        }
    }

    /// Wake Undertow's DaemonReceiver (explicit, foreground, include-stopped).
    fn broadcast(&self, extras: &[(&str, &str)]) -> bool {
        let mut args: Vec<&str> =
            vec!["activity", "broadcast", "--user", "current", "-f", "0x10000020", "-n", &self.cfg.forward];
        for (k, v) in extras {
            args.extend_from_slice(&["--es", k, v]);
        }
        self.run_cmd(&args)
    }

    fn wakelock(&self) -> Option<sys::WakeLock> {
        self.can_wakelock.then(sys::WakeLock::acquire)
    }

    fn connect(&mut self) {
        let _wl = self.wakelock();
        let res = match &mut self.tr {
            Transport::Ntfy(n) => n.open(&self.chans),
            Transport::Autopush(a) => a.open(),
        };
        match res {
            Ok(c) => {
                c.set_streaming();
                self.conn = Some(c);
                self.last_rx = sys::boottime_s();
                self.connected_at = self.last_rx;
                self.probe_sent = None;
                self.retry_at = None;
                self.last_err.clear();
                self.timer.arm_in(self.tr.stale_s());
                log("connected");
                self.pump(); // handshake leftovers
            }
            Err(e) => {
                log(&format!("connect failed: {e}; retry in {}s", self.backoff));
                self.last_err = e;
                self.schedule_retry();
            }
        }
    }

    fn schedule_retry(&mut self) {
        self.retry_at = Some(Instant::now() + Duration::from_secs(self.backoff));
        self.backoff = (self.backoff * 2).min(600);
    }

    fn disconnect(&mut self, why: &str, retry_now: bool) {
        if self.conn.take().is_some() {
            log(&format!("disconnected: {why}"));
            self.last_err = why.to_string();
        }
        // A connection that had been healthy for a while gets a fast retry.
        if retry_now || sys::boottime_s() - self.connected_at > 60 {
            self.backoff = 2;
        }
        self.schedule_retry();
        if retry_now {
            self.retry_at = Some(Instant::now());
        }
    }

    /// Process whatever is in the input buffer.
    fn pump(&mut self) {
        let Some(c) = self.conn.as_mut() else { return };
        let mut events = Vec::new();
        let res = match &mut self.tr {
            Transport::Ntfy(n) => n.feed(c, &self.chans, &mut events),
            Transport::Autopush(a) => a.feed(c, &mut self.chans, &mut events),
        };
        for ev in events {
            self.handle(ev);
        }
        if let Err(e) = res {
            self.disconnect(&e, false);
        }
    }

    fn handle(&mut self, ev: Event) {
        match ev {
            Event::Deliver { chan, id, body, ts } => {
                let Some(pkg) = self.chans.get(&chan).map(|c| c.pkg.clone()) else { return };
                // Undertow needs the allowlist too: it goes foreground for a
                // moment to raise the target app (RaiseService).
                let me = self.cfg.forward.split('/').next().unwrap_or_default().to_string();
                self.allowlist(&me);
                self.allowlist(&pkg);
                let ok = self.broadcast(&[
                    ("ev", "msg"),
                    ("c", &chan),
                    ("i", &id),
                    ("b", &B64.encode(&body)),
                    ("ts", &ts.to_string()),
                ]);
                log(&format!("delivered {id} -> {pkg} ({} bytes){}", body.len(), if ok { "" } else { " FAILED" }));
                if let (true, Transport::Autopush(a), Some(c)) = (ok, &self.tr, self.conn.as_mut())
                    && let Err(e) = a.ack(c, &chan, &id)
                {
                    self.disconnect(&e, true);
                }
            }
            Event::Endpoint { chan, url } => {
                self.broadcast(&[("ev", "ep"), ("c", &chan), ("u", &url)]);
            }
            Event::RegFail { chan, status } => {
                log(&format!("registration of {chan} failed: {status}"));
                self.broadcast(&[("ev", "regfail"), ("c", &chan), ("st", &status.to_string())]);
            }
            Event::NewUaid(u) => {
                log("new uaid assigned; re-registering all channels");
                self.broadcast(&[("ev", "uaid"), ("u", &u)]);
            }
        }
    }

    fn status_json(&self) -> serde_json::Value {
        let now = sys::boottime_s();
        let (kind, server, uaid) = match &self.tr {
            Transport::Ntfy(n) => ("ntfy", n.server.clone(), None),
            Transport::Autopush(a) => ("autopush", a.server.clone(), a.uaid.clone()),
        };
        serde_json::json!({
            "ok": true,
            "version": env!("CARGO_PKG_VERSION"),
            "pid": std::process::id(),
            "uid": unsafe { libc::getuid() },
            "transport": kind,
            "server": server,
            "uaid": uaid,
            "connected": self.conn.is_some(),
            "connected_for_s": if self.conn.is_some() { now - self.connected_at } else { 0 },
            "last_rx_age_s": now - self.last_rx,
            "uptime_s": now - self.started,
            "channels": self.chans.len(),
            "pending_registrations": self.chans.values().filter(|c| c.needs_reg).count(),
            "last_error": self.last_err,
            "wake_alarm": self.timer.wakes_device,
            "netlink": self.netlink.is_some(),
            "wakelocks": self.can_wakelock,
        })
    }

    /// One request per connection: a single JSON line in, a single line out.
    fn control(&mut self, mut s: TcpStream) {
        s.set_read_timeout(Some(Duration::from_secs(2))).ok();
        let mut line = String::new();
        if BufReader::new((&s).take(16 * 1024)).read_line(&mut line).is_err() {
            return;
        }
        let Ok(req) = serde_json::from_str::<serde_json::Value>(&line) else { return };
        let given = req["s"].as_str().unwrap_or("");
        let want = self.cfg.secret.as_deref().unwrap_or("");
        if want.is_empty() || !ct_eq(given.as_bytes(), want.as_bytes()) {
            let _ = s.write_all(b"{\"ok\":false,\"error\":\"auth\"}\n");
            return;
        }
        let reply = self.op(&req);
        let _ = s.write_all(format!("{reply}\n").as_bytes());
    }

    fn op(&mut self, req: &serde_json::Value) -> serde_json::Value {
        let id = req["id"].as_str().unwrap_or("");
        match req["op"].as_str().unwrap_or("") {
            "status" => self.status_json(),
            "tick" => {
                // Watchdog poke from the app's Doze-friendly alarm (shell mode,
                // where we cannot set wake-up alarms ourselves). The app holds a
                // wakelock while we answer, so verify the link synchronously.
                if self.conn.is_some() && sys::boottime_s() - self.last_rx >= self.tr.stale_s() {
                    self.probe_sync();
                }
                if self.conn.is_none() {
                    self.backoff = 2;
                    self.connect();
                }
                self.status_json()
            }
            "add" => {
                let pkg = req["pkg"].as_str().unwrap_or("");
                if !valid_id(id) || !valid_pkg(pkg) {
                    return serde_json::json!({"ok": false, "error": "bad id/pkg"});
                }
                let vapid = req["vapid"].as_str().filter(|v| !v.is_empty()).map(String::from);
                let needs_reg = matches!(self.tr, Transport::Autopush(_));
                let ch = Chan { pkg: pkg.into(), vapid, needs_reg };
                let existed = self.chans.insert(id.into(), ch.clone()).is_some();
                match &self.tr {
                    Transport::Autopush(a) => match self.conn.as_mut() {
                        Some(c) => {
                            if let Err(e) = a.register(c, id, &ch) {
                                self.disconnect(&e, true);
                            }
                        }
                        None => self.retry_at = Some(Instant::now()),
                    },
                    // ntfy subscribes per URL: reconnect shortly with the new topic set.
                    Transport::Ntfy(_) => {
                        if !existed {
                            self.reconnect_soon();
                        }
                    }
                }
                serde_json::json!({"ok": true})
            }
            "del" => {
                if self.chans.remove(id).is_some() {
                    match &self.tr {
                        Transport::Autopush(a) => {
                            if let Some(c) = self.conn.as_mut()
                                && let Err(e) = a.unregister(c, id)
                            {
                                self.disconnect(&e, true);
                            }
                        }
                        Transport::Ntfy(_) => self.reconnect_soon(),
                    }
                }
                serde_json::json!({"ok": true})
            }
            "quit" => {
                log("quit requested");
                std::process::exit(0);
            }
            _ => serde_json::json!({"ok": false, "error": "unknown op"}),
        }
    }

    /// Watchdog timer fired: probe a quiet connection, or give up on one that
    /// did not answer its probe.
    fn check_liveness(&mut self) {
        if self.conn.is_none() {
            return;
        }
        let now = sys::boottime_s();
        if let Some(sent) = self.probe_sent {
            if now - sent >= PROBE_WAIT_S {
                self.disconnect("no answer to liveness probe", true);
            } else {
                self.timer.arm_in(PROBE_WAIT_S - (now - sent));
            }
            return;
        }
        let quiet = now - self.last_rx;
        if quiet < self.tr.stale_s() {
            self.timer.arm_in(self.tr.stale_s() - quiet);
            return;
        }
        match (&self.tr, self.conn.as_mut()) {
            (Transport::Autopush(a), Some(c)) => {
                if let Err(e) = a.ping(c) {
                    return self.disconnect(&e, true);
                }
                if verbose() {
                    log("liveness probe sent");
                }
                self.probe_sent = Some(now);
                self.timer.arm_in(PROBE_WAIT_S);
            }
            // ntfy streams can't be pinged; its server keepalives stopped.
            _ => self.disconnect("stream stale", true),
        }
    }

    /// Blocking variant used by the app's tick: probe and wait for any reply.
    fn probe_sync(&mut self) {
        let Some(c) = self.conn.as_mut() else { return };
        let ok = match &self.tr {
            Transport::Autopush(a) => a.ping(c).is_ok(),
            Transport::Ntfy(_) => false,
        };
        if ok {
            let mut pfd = libc::pollfd { fd: c.fd(), events: libc::POLLIN, revents: 0 };
            let n = unsafe { libc::poll(&mut pfd, 1, (PROBE_WAIT_S * 1000) as i32) };
            if n == 1 && matches!(c.fill(), Ok(true)) {
                self.last_rx = sys::boottime_s();
                self.probe_sent = None;
                self.timer.arm_in(self.tr.stale_s());
                self.pump();
                return;
            }
        }
        self.disconnect("no answer to liveness probe (tick)", true);
    }

    /// Coalesce bursts of add/del (apps often register several tokens at once).
    fn reconnect_soon(&mut self) {
        self.conn = None;
        self.retry_at = Some(Instant::now() + Duration::from_millis(1500));
        self.backoff = 2;
    }

    fn on_network_change(&mut self) {
        if let Some(fd) = self.netlink {
            sys::drain_fd(fd);
        }
        match &self.conn {
            Some(c) => {
                if let Some(ip) = c.local_ip
                    && !sys::local_addr_present(ip)
                {
                    self.disconnect("local address went away", false);
                    self.retry_at = Some(Instant::now() + Duration::from_secs(1));
                    self.backoff = 2;
                }
            }
            None => {
                // Network may be back: retry soon (debounced) with a fresh backoff.
                self.retry_at = Some(Instant::now() + Duration::from_secs(1));
                self.backoff = 2;
            }
        }
    }

    fn run(&mut self) -> ! {
        loop {
            let now = Instant::now();
            if self.conn.is_none() && !self.chans.is_empty() && self.retry_at.is_some_and(|t| t <= now) {
                self.connect();
            }
            if self.chans.is_empty() {
                // Nothing registered: hold no connection at all.
                self.conn = None;
                self.retry_at = None;
            }
            let timeout_ms = match (self.conn.is_none(), self.retry_at) {
                (true, Some(t)) => t.saturating_duration_since(Instant::now()).as_millis().min(i32::MAX as u128) as i32,
                _ => -1,
            };
            let mut fds: Vec<libc::pollfd> = Vec::with_capacity(4);
            let mut push = |fd: i32| fds.push(libc::pollfd { fd, events: libc::POLLIN, revents: 0 });
            let conn_fd = self.conn.as_ref().map(|c| c.fd()).unwrap_or(-1);
            push(conn_fd);
            push(self.timer.fd);
            push(self.netlink.unwrap_or(-1));
            push(self.listener.as_ref().map(|l| l.as_raw_fd()).unwrap_or(-1));
            let n = unsafe { libc::poll(fds.as_mut_ptr(), fds.len() as _, timeout_ms) };
            if n <= 0 {
                continue; // timeout (retry due) or EINTR
            }
            let _wl = self.wakelock();
            if fds[0].revents != 0 && self.conn.is_some() {
                let r = self.conn.as_mut().unwrap().fill();
                match r {
                    Ok(true) => {
                        self.last_rx = sys::boottime_s();
                        self.probe_sent = None;
                        self.timer.arm_in(self.tr.stale_s());
                        self.pump();
                    }
                    Ok(false) => self.disconnect("closed by server", false),
                    Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {}
                    Err(e) => self.disconnect(&format!("read: {e}"), false),
                }
            }
            if fds[1].revents != 0 {
                self.timer.drain();
                self.check_liveness();
            }
            if fds[2].revents != 0 {
                self.on_network_change();
            }
            if fds[3].revents != 0
                && let Some(Ok((s, _))) = self.listener.as_ref().map(|l| l.accept())
            {
                self.control(s);
            }
        }
    }
}

fn ct_eq(a: &[u8], b: &[u8]) -> bool {
    a.len() == b.len() && a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

fn main() {
    let mut transport = "autopush".to_string();
    let mut server: Option<String> = None;
    let mut forward = String::new();
    let mut chans = Chans::new();
    let mut uaid = None;
    let mut since = None;
    let mut stale_s: Option<i64> = None;
    let mut allowlist_ms = 20_000u64;
    let mut cmd = "/system/bin/cmd".to_string();
    let mut dry_run = false;
    let mut ctl_port: u16 = 0;

    let mut it = std::env::args().skip(1);
    while let Some(a) = it.next() {
        let mut val = || it.next().unwrap_or_else(|| usage());
        match a.as_str() {
            "--transport" => transport = val(),
            "--server" => server = Some(val()),
            "--forward" => forward = val(),
            "--chan" => {
                let v = val();
                let mut p = v.split(',');
                let id = p.next().unwrap_or("").to_string();
                let pkg = p.next().unwrap_or("").to_string();
                let vapid = p.next().filter(|s| !s.is_empty()).map(String::from);
                let needs_reg = p.next() == Some("new");
                if !valid_id(&id) || !valid_pkg(&pkg) {
                    eprintln!("bad --chan {v:?}");
                    std::process::exit(2);
                }
                chans.insert(id, Chan { pkg, vapid, needs_reg });
            }
            "--uaid" => uaid = Some(val()).filter(|s| !s.is_empty()),
            "--since" => since = Some(val()).filter(|s| valid_id(s)),
            "--stale-s" => stale_s = Some(val().parse().unwrap_or_else(|_| usage())),
            "--allowlist-ms" => allowlist_ms = val().parse().unwrap_or_else(|_| usage()),
            "--cmd" => cmd = val(),
            "--dry-run" => dry_run = true,
            "--verbose" => VERBOSE.store(true, std::sync::atomic::Ordering::Relaxed),
            "--ctl-port" => ctl_port = val().parse().unwrap_or_else(|_| usage()),
            _ => usage(),
        }
    }
    if forward.is_empty() {
        usage();
    }
    let tr = match transport.as_str() {
        "autopush" => Transport::Autopush(Autopush::new(
            server.unwrap_or_else(|| AUTOPUSH_DEFAULT.into()),
            uaid,
            stale_s.unwrap_or(AUTOPUSH_STALE_S),
        )),
        "ntfy" => Transport::Ntfy(Ntfy::new(
            server.unwrap_or_else(|| "https://ntfy.sh".into()).trim_end_matches('/').to_string(),
            std::env::var("UNDERTOW_AUTH").ok().filter(|s| !s.is_empty()),
            since,
            stale_s.unwrap_or(150),
        )),
        _ => usage(),
    };
    let secret = std::env::var("UNDERTOW_SECRET").ok().filter(|s| s.len() >= 16);
    // Keep secrets out of any child process environment.
    unsafe {
        std::env::remove_var("UNDERTOW_SECRET");
        std::env::remove_var("UNDERTOW_AUTH");
    }

    // Preferred port range first (the app can find us without any broadcast),
    // then any free port.
    let listener = (0..8u16)
        .filter(|_| ctl_port != 0)
        .find_map(|i| TcpListener::bind(("127.0.0.1", ctl_port.saturating_add(i))).ok())
        .or_else(|| TcpListener::bind("127.0.0.1:0").ok());
    if let Some(l) = &listener {
        l.set_nonblocking(true).ok();
    }
    let can_wakelock = {
        let w = sys::WakeLock::acquire();
        let ok = std::fs::metadata("/sys/power/wake_lock").is_ok()
            && std::fs::OpenOptions::new().write(true).open("/sys/power/wake_lock").is_ok();
        drop(w);
        ok
    };
    let now = sys::boottime_s();
    let mut d = Daemon {
        cfg: Config { forward, allowlist_ms, cmd, dry_run, secret },
        chans,
        tr,
        conn: None,
        last_rx: now,
        probe_sent: None,
        connected_at: 0,
        started: now,
        retry_at: Some(Instant::now()),
        backoff: 2,
        last_err: String::new(),
        timer: sys::Timer::new(),
        netlink: sys::netlink_socket(),
        listener,
        can_wakelock,
        allowlisted: std::collections::HashMap::new(),
    };
    let port = d.listener.as_ref().and_then(|l| l.local_addr().ok()).map(|a| a.port()).unwrap_or(0);
    log(&format!(
        "undertowd {} uid={} transport={} channels={} ctl_port={port} wake_alarm={} netlink={} wakelocks={}",
        env!("CARGO_PKG_VERSION"),
        unsafe { libc::getuid() },
        transport,
        d.chans.len(),
        d.timer.wakes_device,
        d.netlink.is_some(),
        d.can_wakelock
    ));
    // Tell the app where to reach us (one wake-up per daemon start).
    d.broadcast(&[("ev", "ctl"), ("port", &port.to_string()), ("pid", &std::process::id().to_string())]);
    d.run()
}
