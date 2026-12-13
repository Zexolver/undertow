//! undertowd — the privileged half of Undertow.
//!
//! Runs as shell (uid 2000, started through any Shizuku-compatible server) or
//! as root. Because its uid is below 10000 it is not caught by Doze's network
//! firewall or by the cached-app freezer, so the Undertow app itself never has
//! to stay alive. It keeps ONE ntfy JSON stream open for every registered
//! UnifiedPush topic and, when a message arrives:
//!   1. temp-allowlists the target app (what Play Services does for FCM),
//!   2. wakes Undertow's receiver with a single explicit broadcast, which hands
//!      the encrypted payload to the target app as a UnifiedPush MESSAGE.
//!
//! The daemon is stateless: the app restarts it with a new argument list
//! whenever the set of registrations changes.

mod http;
mod power;

use base64::Engine;
use base64::engine::general_purpose::STANDARD as B64;
use std::collections::{HashMap, VecDeque};
use std::io::BufRead;
use std::process::Command;
use std::sync::Arc;
use std::sync::atomic::{AtomicI64, Ordering};
use std::time::Duration;

#[derive(Clone)]
pub struct Config {
    server: String,
    /// "pkg/.Receiver" component that receives forwarded messages.
    forward: String,
    /// topic -> target package
    subs: HashMap<String, String>,
    since: Option<i64>,
    auth: Option<String>,
    allowlist_ms: u64,
    /// If nothing (not even a keepalive) is received for this long, reconnect.
    stale_s: i64,
    /// Watchdog period (minutes). Uses a wake-up alarm when running as root.
    watchdog_min: u64,
    cmd: String,
    dry_run: bool,
}

fn usage() -> ! {
    eprintln!(
        "usage: undertowd --server URL --forward PKG/CLS --sub TOPIC=PKG [--sub ...]\n\
         \t[--since UNIX] [--allowlist-ms N] [--stale-s N] [--watchdog-min N]\n\
         \t[--cmd PATH] [--dry-run]\n\
         env: UNDERTOW_AUTH='Bearer tk_...' (optional)"
    );
    std::process::exit(2)
}

fn parse_args() -> Config {
    let mut c = Config {
        server: String::new(),
        forward: String::new(),
        subs: HashMap::new(),
        since: None,
        auth: std::env::var("UNDERTOW_AUTH")
            .ok()
            .filter(|s| !s.is_empty()),
        allowlist_ms: 20_000,
        stale_s: 150,
        watchdog_min: 15,
        cmd: "/system/bin/cmd".into(),
        dry_run: false,
    };
    let mut it = std::env::args().skip(1);
    while let Some(a) = it.next() {
        let mut val = || it.next().unwrap_or_else(|| usage());
        match a.as_str() {
            "--server" => c.server = val().trim_end_matches('/').to_string(),
            "--forward" => c.forward = val(),
            "--sub" => {
                let v = val();
                let (t, p) = v.split_once('=').unwrap_or_else(|| usage());
                c.subs.insert(t.to_string(), p.to_string());
            }
            "--since" => c.since = val().parse().ok(),
            "--allowlist-ms" => c.allowlist_ms = val().parse().unwrap_or_else(|_| usage()),
            "--stale-s" => c.stale_s = val().parse().unwrap_or_else(|_| usage()),
            "--watchdog-min" => c.watchdog_min = val().parse().unwrap_or_else(|_| usage()),
            "--cmd" => c.cmd = val(),
            "--dry-run" => c.dry_run = true,
            _ => usage(),
        }
    }
    if c.server.is_empty() || c.forward.is_empty() || c.subs.is_empty() {
        usage();
    }
    for t in c.subs.keys() {
        if t.is_empty()
            || !t
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
        {
            eprintln!("invalid topic {t:?}");
            std::process::exit(2);
        }
    }
    c
}

fn log(msg: &str) {
    eprintln!("[{}] {msg}", power::unix_now());
}

/// Run `cmd <args>` (or print it in dry-run mode). Never goes through a shell.
fn run_cmd(cfg: &Config, args: &[&str]) {
    if cfg.dry_run {
        println!("CMD {}", args.join(" "));
        return;
    }
    match Command::new(&cfg.cmd).args(args).output() {
        Ok(o) if !o.status.success() => log(&format!(
            "cmd {:?} failed: {}",
            args.first(),
            String::from_utf8_lossy(&o.stderr).trim()
        )),
        Err(e) => log(&format!("cannot run {}: {e}", cfg.cmd)),
        _ => {}
    }
}

fn forward_pkg(cfg: &Config) -> &str {
    cfg.forward.split('/').next().unwrap_or("")
}

fn broadcast(cfg: &Config, extras: &[(&str, &str)]) {
    // 0x10000020 = FLAG_RECEIVER_FOREGROUND | FLAG_INCLUDE_STOPPED_PACKAGES
    let mut args: Vec<&str> = vec![
        "activity",
        "broadcast",
        "--user",
        "current",
        "-f",
        "0x10000020",
        "-n",
        &cfg.forward,
    ];
    for (k, v) in extras {
        args.extend_from_slice(&["--es", k, v]);
    }
    run_cmd(cfg, &args);
}

fn allowlist(cfg: &Config, pkg: &str) {
    let ms = cfg.allowlist_ms.to_string();
    run_cmd(cfg, &["deviceidle", "tempwhitelist", "-d", &ms, pkg]);
}

struct State {
    since: Option<i64>,
    seen: VecDeque<String>,
    connected_reported: Option<bool>,
}

impl State {
    fn report(&mut self, cfg: &Config, up: bool, err: &str) {
        if self.connected_reported == Some(up) {
            return;
        }
        self.connected_reported = Some(up);
        // Status updates are rare (state changes only), so waking the app is fine.
        broadcast(cfg, &[("ev", if up { "up" } else { "down" }), ("err", err)]);
    }
}

fn handle_line(cfg: &Config, st: &mut State, line: &str) {
    let Ok(v) = serde_json::from_str::<serde_json::Value>(line) else {
        return;
    };
    let ev = v["event"].as_str().unwrap_or("");
    if ev != "message" {
        return; // open / keepalive / poll_request: liveness already recorded
    }
    let (Some(id), Some(topic)) = (v["id"].as_str(), v["topic"].as_str()) else {
        return;
    };
    let time = v["time"].as_i64().unwrap_or(0);
    if st.seen.iter().any(|s| s == id) {
        return;
    }
    st.seen.push_back(id.to_string());
    if st.seen.len() > 128 {
        st.seen.pop_front();
    }
    st.since = Some(st.since.unwrap_or(0).max(time));
    let Some(pkg) = cfg.subs.get(topic) else {
        return;
    };

    let msg = v["message"].as_str().unwrap_or("");
    let body_b64 = if v["encoding"].as_str() == Some("base64") {
        msg.to_string()
    } else {
        B64.encode(msg.as_bytes())
    };
    if body_b64.is_empty() {
        return;
    }
    let _wl = power::WakeLock::acquire();
    allowlist(cfg, pkg);
    allowlist(cfg, forward_pkg(cfg));
    let ts = time.to_string();
    broadcast(
        cfg,
        &[
            ("ev", "msg"),
            ("t", topic),
            ("i", id),
            ("b", &body_b64),
            ("ts", &ts),
        ],
    );
    log(&format!("delivered {id} -> {pkg}"));
}

fn session(
    cfg: &Config,
    st: &mut State,
    last_rx: &Arc<AtomicI64>,
    conn: &http::Killer,
) -> Result<(), String> {
    let mut topics: Vec<&str> = cfg.subs.keys().map(String::as_str).collect();
    topics.sort();
    let mut path = format!("/{}/json", topics.join(","));
    if let Some(s) = st.since {
        path.push_str(&format!("?since={s}"));
    }
    let url = format!("{}{}", cfg.server, path);
    let mut reader = http::get_stream(&url, cfg.auth.as_deref(), cfg.stale_s as u64, conn)?;
    last_rx.store(power::boottime_s(), Ordering::Relaxed);
    st.report(cfg, true, "");
    log("connected");
    let mut line = String::new();
    loop {
        line.clear();
        let n = reader
            .read_line(&mut line)
            .map_err(|e| format!("read: {e}"))?;
        if n == 0 {
            return Err("server closed stream".into());
        }
        last_rx.store(power::boottime_s(), Ordering::Relaxed);
        handle_line(cfg, st, line.trim());
    }
}

fn main() {
    let cfg = parse_args();
    log(&format!(
        "undertowd {} starting, {} topic(s)",
        env!("CARGO_PKG_VERSION"),
        cfg.subs.len()
    ));
    let last_rx = Arc::new(AtomicI64::new(power::boottime_s()));
    let killer = http::Killer::default();

    // Watchdog: catches connections that died while the CPU was suspended
    // (socket read timeouts use a clock that stops during suspend).
    {
        let (last_rx, killer, stale, period) = (
            last_rx.clone(),
            killer.clone(),
            cfg.stale_s,
            cfg.watchdog_min.max(1) * 60,
        );
        std::thread::spawn(move || {
            let timer = power::Timer::new(period);
            loop {
                timer.wait();
                if power::boottime_s() - last_rx.load(Ordering::Relaxed) > stale {
                    log("watchdog: stream stale, reconnecting");
                    killer.kill();
                }
            }
        });
    }

    let mut st = State {
        since: cfg.since,
        seen: VecDeque::new(),
        connected_reported: None,
    };
    let mut backoff = 5u64;
    loop {
        let started = power::boottime_s();
        let res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            session(&cfg, &mut st, &last_rx, &killer)
        }));
        let err = match res {
            Ok(Err(e)) => e,
            Ok(Ok(())) => "closed".into(),
            Err(_) => "panic".into(),
        };
        log(&format!("disconnected: {err}"));
        if power::boottime_s() - started > 60 {
            backoff = 5; // the connection had been healthy; retry quickly
        } else {
            st.report(&cfg, false, &err);
        }
        std::thread::sleep(Duration::from_secs(backoff));
        backoff = (backoff * 2).min(300);
    }
}
