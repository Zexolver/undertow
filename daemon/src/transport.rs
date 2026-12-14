//! Push transports. Both parse incrementally from `Conn::inbuf` so they fit
//! the single-threaded poll loop.

use crate::net::{find, parse_url, Conn};
use base64::Engine;
use base64::engine::general_purpose::{STANDARD, URL_SAFE, URL_SAFE_NO_PAD};
use std::collections::{BTreeMap, VecDeque};

#[derive(Clone, Debug)]
pub struct Chan {
    pub pkg: String,
    /// VAPID public key (autopush only).
    pub vapid: Option<String>,
    /// Must be (re)registered with the push server (autopush only).
    pub needs_reg: bool,
}

pub type Chans = BTreeMap<String, Chan>;

#[derive(Debug, PartialEq)]
pub enum Event {
    Deliver { chan: String, id: String, body: Vec<u8>, ts: i64 },
    Endpoint { chan: String, url: String },
    RegFail { chan: String, status: i64 },
    NewUaid(String),
}

pub enum Transport {
    Ntfy(Ntfy),
    Autopush(Autopush),
}

impl Transport {
    /// Seconds without any traffic after which the stream counts as dead.
    pub fn stale_s(&self) -> i64 {
        match self {
            Transport::Ntfy(n) => n.stale_s,
            Transport::Autopush(a) => a.stale_s,
        }
    }
}

// ───────────────────────────── ntfy ─────────────────────────────

pub struct Ntfy {
    pub server: String,
    pub auth: Option<String>,
    /// Last delivered message id; ntfy's since=<id> is exclusive, so a
    /// reconnect or restart never re-delivers (since=<time> would).
    pub since: Option<String>,
    pub stale_s: i64,
    seen: VecDeque<String>,
    chunked: bool,
    chunk_left: usize,
    body: Vec<u8>,
}

impl Ntfy {
    pub fn new(server: String, auth: Option<String>, since: Option<String>, stale_s: i64) -> Ntfy {
        Ntfy { server, auth, since, stale_s, seen: VecDeque::new(), chunked: false, chunk_left: 0, body: Vec::new() }
    }

    pub fn open(&mut self, chans: &Chans) -> Result<Conn, String> {
        if chans.is_empty() {
            return Err("no channels".into());
        }
        let topics: Vec<&str> = chans.keys().map(String::as_str).collect();
        let mut path = format!("/{}/json", topics.join(","));
        if let Some(s) = &self.since {
            path.push_str(&format!("?since={s}"));
        }
        let u = parse_url(&format!("{}{}", self.server, path))?;
        let mut c = Conn::connect(&u)?;
        let mut req = format!(
            "GET {} HTTP/1.1\r\nHost: {}\r\nUser-Agent: undertowd/{}\r\nAccept: application/x-ndjson\r\n",
            u.path,
            u.host_header(),
            env!("CARGO_PKG_VERSION")
        );
        if let Some(a) = &self.auth {
            req.push_str(&format!("Authorization: {a}\r\n"));
        }
        req.push_str("\r\n");
        let (code, headers) = c.http_request(&req)?;
        if code != 200 {
            return Err(format!("http {code}"));
        }
        self.chunked = headers.iter().any(|(k, v)| k == "transfer-encoding" && v.to_ascii_lowercase().contains("chunked"));
        self.chunk_left = 0;
        self.body.clear();
        Ok(c)
    }

    /// De-chunk what is available and handle complete JSON lines.
    pub fn feed(&mut self, c: &mut Conn, chans: &Chans, out: &mut Vec<Event>) -> Result<(), String> {
        if self.chunked {
            loop {
                if self.chunk_left == 0 {
                    while c.inbuf.starts_with(b"\r\n") {
                        c.inbuf.drain(..2);
                    }
                    let Some(e) = find(&c.inbuf, b"\r\n") else { break };
                    let line = String::from_utf8_lossy(&c.inbuf[..e]).to_string();
                    let hex = line.split(';').next().unwrap_or("").trim();
                    let n = usize::from_str_radix(hex, 16).map_err(|_| format!("bad chunk size {hex:?}"))?;
                    c.inbuf.drain(..e + 2);
                    if n == 0 {
                        return Err("stream ended".into());
                    }
                    self.chunk_left = n;
                }
                if c.inbuf.is_empty() {
                    break;
                }
                let take = self.chunk_left.min(c.inbuf.len());
                self.body.extend(c.inbuf.drain(..take));
                self.chunk_left -= take;
            }
        } else {
            self.body.append(&mut c.inbuf);
        }
        while let Some(nl) = self.body.iter().position(|&b| b == b'\n') {
            let line: Vec<u8> = self.body.drain(..=nl).collect();
            self.line(&String::from_utf8_lossy(&line), chans, out);
        }
        if self.body.len() > 64 * 1024 {
            return Err("line too long".into());
        }
        Ok(())
    }

    fn line(&mut self, line: &str, chans: &Chans, out: &mut Vec<Event>) {
        let Ok(v) = serde_json::from_str::<serde_json::Value>(line.trim()) else { return };
        if v["event"].as_str() != Some("message") {
            return; // open / keepalive: liveness already recorded by the loop
        }
        let (Some(id), Some(topic)) = (v["id"].as_str(), v["topic"].as_str()) else { return };
        if self.seen.iter().any(|s| s == id) {
            return;
        }
        self.seen.push_back(id.to_string());
        if self.seen.len() > 128 {
            self.seen.pop_front();
        }
        let ts = v["time"].as_i64().unwrap_or(0);
        self.since = Some(id.to_string());
        if !chans.contains_key(topic) {
            return;
        }
        let msg = v["message"].as_str().unwrap_or("");
        let body = if v["encoding"].as_str() == Some("base64") {
            STANDARD.decode(msg).unwrap_or_default()
        } else {
            msg.as_bytes().to_vec()
        };
        if !body.is_empty() {
            out.push(Event::Deliver { chan: topic.into(), id: id.into(), body, ts });
        }
    }
}

// ─────────────────────── Mozilla autopush (WebPush) ───────────────────────

pub struct Autopush {
    pub server: String,
    pub uaid: Option<String>,
    pub stale_s: i64,
    hello_done: bool,
    frag: Vec<u8>,
    frag_op: u8,
}

impl Autopush {
    pub fn new(server: String, uaid: Option<String>, stale_s: i64) -> Autopush {
        Autopush { server, uaid, stale_s, hello_done: false, frag: Vec::new(), frag_op: 0 }
    }

    pub fn open(&mut self) -> Result<Conn, String> {
        let u = parse_url(&self.server)?;
        let mut c = Conn::connect(&u)?;
        let key = STANDARD.encode(crate::sys::random_bytes::<16>());
        let req = format!(
            "GET {} HTTP/1.1\r\nHost: {}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\
             Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\nUser-Agent: undertowd/{}\r\n\r\n",
            u.path,
            u.host_header(),
            env!("CARGO_PKG_VERSION")
        );
        let (code, _) = c.http_request(&req)?;
        if code != 101 {
            return Err(format!("websocket upgrade failed: http {code}"));
        }
        self.hello_done = false;
        self.frag.clear();
        let hello = serde_json::json!({"messageType": "hello", "uaid": self.uaid.clone().unwrap_or_default(), "use_webpush": true});
        send_text(&mut c, &hello.to_string())?;
        Ok(c)
    }

    pub fn register(&self, c: &mut Conn, id: &str, ch: &Chan) -> Result<(), String> {
        if !self.hello_done {
            return Ok(()); // done right after hello
        }
        let mut m = serde_json::json!({"messageType": "register", "channelID": id});
        if let Some(k) = &ch.vapid {
            m["key"] = k.clone().into();
        }
        send_text(c, &m.to_string())
    }

    pub fn unregister(&self, c: &mut Conn, id: &str) -> Result<(), String> {
        send_text(c, &serde_json::json!({"messageType": "unregister", "channelID": id}).to_string())
    }

    /// Liveness probe: a WebSocket ping; the server answers with a pong.
    pub fn ping(&self, c: &mut Conn) -> Result<(), String> {
        send_frame(c, 0x9, b"u")
    }

    pub fn ack(&self, c: &mut Conn, chan: &str, version: &str) -> Result<(), String> {
        let m = serde_json::json!({"messageType": "ack", "updates": [{"channelID": chan, "version": version, "code": 100}]});
        send_text(c, &m.to_string())
    }

    pub fn feed(&mut self, c: &mut Conn, chans: &mut Chans, out: &mut Vec<Event>) -> Result<(), String> {
        while let Some((fin, op, payload)) = parse_frame(&mut c.inbuf)? {
            match op {
                0x9 => {
                    if crate::verbose() {
                        crate::log("ws ping from server");
                    }
                    send_frame(c, 0xA, &payload)? // pong
                }
                0xA => {
                    if crate::verbose() {
                        crate::log("ws pong from server");
                    }
                }
                0x8 => {
                    let _ = send_frame(c, 0x8, &payload);
                    let code = if payload.len() >= 2 { u16::from_be_bytes([payload[0], payload[1]]) } else { 0 };
                    return Err(format!("server closed websocket ({code})"));
                }
                0x0..=0x2 => {
                    if op != 0 {
                        self.frag_op = op;
                        self.frag.clear();
                    }
                    self.frag.extend_from_slice(&payload);
                    if self.frag.len() > 1 << 20 {
                        return Err("message too large".into());
                    }
                    if fin && self.frag_op == 0x1 {
                        let text = String::from_utf8_lossy(&std::mem::take(&mut self.frag)).to_string();
                        self.message(c, &text, chans, out)?;
                    }
                }
                _ => return Err(format!("unknown ws opcode {op}")),
            }
        }
        Ok(())
    }

    fn message(&mut self, c: &mut Conn, text: &str, chans: &mut Chans, out: &mut Vec<Event>) -> Result<(), String> {
        if crate::verbose() {
            crate::log(&format!("ws text: {}", text.chars().take(120).collect::<String>()));
        }
        let Ok(v) = serde_json::from_str::<serde_json::Value>(text) else { return Ok(()) };
        match v["messageType"].as_str().unwrap_or("") {
            "hello" => {
                let status = v["status"].as_i64().unwrap_or(0);
                if status != 200 {
                    return Err(format!("hello rejected: {status}"));
                }
                let uaid = v["uaid"].as_str().unwrap_or("").to_string();
                if self.uaid.as_deref() != Some(uaid.as_str()) {
                    // New identity: every endpoint is gone, register all again.
                    self.uaid = Some(uaid.clone());
                    out.push(Event::NewUaid(uaid));
                    chans.values_mut().for_each(|ch| ch.needs_reg = true);
                }
                self.hello_done = true;
                for (id, ch) in chans.iter().filter(|(_, ch)| ch.needs_reg) {
                    self.register(c, id, ch)?;
                }
            }
            "register" => {
                let id = v["channelID"].as_str().unwrap_or("").to_string();
                let status = v["status"].as_i64().unwrap_or(0);
                if let Some(ch) = chans.get_mut(&id) {
                    ch.needs_reg = false;
                }
                match v["pushEndpoint"].as_str() {
                    Some(url) if status == 200 => out.push(Event::Endpoint { chan: id, url: url.into() }),
                    _ => out.push(Event::RegFail { chan: id, status }),
                }
            }
            "notification" => {
                let chan = v["channelID"].as_str().unwrap_or("").to_string();
                let version = v["version"].as_str().unwrap_or("").to_string();
                if !chans.contains_key(&chan) {
                    // Unknown channel: ack it and tell the server to drop it.
                    self.ack(c, &chan, &version)?;
                    return self.unregister(c, &chan);
                }
                let data = v["data"].as_str().unwrap_or("");
                let body = URL_SAFE_NO_PAD
                    .decode(data.trim_end_matches('='))
                    .or_else(|_| URL_SAFE.decode(data))
                    .or_else(|_| STANDARD.decode(data))
                    .unwrap_or_default();
                if body.is_empty() {
                    return self.ack(c, &chan, &version);
                }
                // Ack is sent by the loop after delivery succeeded.
                out.push(Event::Deliver { chan, id: version, body, ts: crate::sys::unix_now() });
            }
            _ => {} // "{}" ping replies, broadcasts, urgency
        }
        Ok(())
    }
}

fn send_text(c: &mut Conn, s: &str) -> Result<(), String> {
    send_frame(c, 0x1, s.as_bytes())
}

/// Client frames must be masked (RFC 6455 §5.3).
fn send_frame(c: &mut Conn, op: u8, payload: &[u8]) -> Result<(), String> {
    let mut f = Vec::with_capacity(payload.len() + 14);
    f.push(0x80 | op);
    let n = payload.len();
    if n < 126 {
        f.push(0x80 | n as u8);
    } else if n <= 0xFFFF {
        f.push(0x80 | 126);
        f.extend_from_slice(&(n as u16).to_be_bytes());
    } else {
        f.push(0x80 | 127);
        f.extend_from_slice(&(n as u64).to_be_bytes());
    }
    let mask = crate::sys::random_bytes::<4>();
    f.extend_from_slice(&mask);
    f.extend(payload.iter().enumerate().map(|(i, b)| b ^ mask[i % 4]));
    c.write_all(&f).map_err(|e| format!("ws write: {e}"))
}

/// Pop one complete frame from `buf`: (fin, opcode, unmasked payload).
fn parse_frame(buf: &mut Vec<u8>) -> Result<Option<(bool, u8, Vec<u8>)>, String> {
    if buf.len() < 2 {
        return Ok(None);
    }
    let fin = buf[0] & 0x80 != 0;
    let op = buf[0] & 0x0F;
    let masked = buf[1] & 0x80 != 0;
    let mut idx = 2;
    let len = match buf[1] & 0x7F {
        126 => {
            if buf.len() < 4 {
                return Ok(None);
            }
            idx = 4;
            u16::from_be_bytes([buf[2], buf[3]]) as usize
        }
        127 => {
            if buf.len() < 10 {
                return Ok(None);
            }
            idx = 10;
            let l = u64::from_be_bytes(buf[2..10].try_into().unwrap());
            if l > 1 << 20 {
                return Err("frame too large".into());
            }
            l as usize
        }
        l => l as usize,
    };
    let mask = if masked {
        if buf.len() < idx + 4 {
            return Ok(None);
        }
        let m = [buf[idx], buf[idx + 1], buf[idx + 2], buf[idx + 3]];
        idx += 4;
        Some(m)
    } else {
        None
    };
    if buf.len() < idx + len {
        return Ok(None);
    }
    let mut payload: Vec<u8> = buf[idx..idx + len].to_vec();
    if let Some(m) = mask {
        payload.iter_mut().enumerate().for_each(|(i, b)| *b ^= m[i % 4]);
    }
    buf.drain(..idx + len);
    Ok(Some((fin, op, payload)))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn frames() {
        let mut b = vec![0x81, 0x05, b'h', b'e', b'l', b'l', b'o', 0x89, 0x00, 0x81];
        assert_eq!(parse_frame(&mut b).unwrap(), Some((true, 1, b"hello".to_vec())));
        assert_eq!(parse_frame(&mut b).unwrap(), Some((true, 9, vec![])));
        assert_eq!(parse_frame(&mut b).unwrap(), None); // incomplete
        assert_eq!(b, vec![0x81]);
        let mut big = vec![0x82, 126, 0x01, 0x00];
        big.extend(vec![7u8; 256]);
        let (_, op, p) = parse_frame(&mut big).unwrap().unwrap();
        assert!(op == 2 && p.len() == 256 && big.is_empty());
    }
}
