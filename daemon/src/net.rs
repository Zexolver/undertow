//! TCP(+TLS) connection designed for a poll() loop: `fill()` is called only
//! when the socket is readable and appends decrypted bytes to `inbuf`.

use std::io::{self, Read, Write};
use std::net::{IpAddr, TcpStream, ToSocketAddrs};
use std::os::fd::{AsRawFd, RawFd};
use std::sync::{Arc, OnceLock};
use std::time::Duration;

pub struct Url {
    pub tls: bool,
    pub host: String,
    pub port: u16,
    pub path: String,
}

pub fn parse_url(url: &str) -> Result<Url, String> {
    let (tls, rest) = if let Some(r) = url.strip_prefix("https://").or_else(|| url.strip_prefix("wss://")) {
        (true, r)
    } else if let Some(r) = url.strip_prefix("http://").or_else(|| url.strip_prefix("ws://")) {
        (false, r)
    } else {
        return Err("url must start with https://, http://, wss:// or ws://".into());
    };
    let (authority, path) = match rest.find('/') {
        Some(i) => (&rest[..i], rest[i..].to_string()),
        None => (rest, "/".to_string()),
    };
    let (host, port) = if let Some(v6) = authority.strip_prefix('[') {
        let (h, after) = v6.split_once(']').ok_or("bad ipv6 host")?;
        let port = match after.strip_prefix(':') {
            Some(p) => p.parse().map_err(|_| "bad port")?,
            None => default_port(tls),
        };
        (h.to_string(), port)
    } else if let Some((h, p)) = authority.rsplit_once(':') {
        (h.to_string(), p.parse().map_err(|_| "bad port")?)
    } else {
        (authority.to_string(), default_port(tls))
    };
    Ok(Url { tls, host, port, path })
}

fn default_port(tls: bool) -> u16 {
    if tls { 443 } else { 80 }
}

impl Url {
    pub fn host_header(&self) -> String {
        let h = if self.host.contains(':') { format!("[{}]", self.host) } else { self.host.clone() };
        if self.port == default_port(self.tls) { h } else { format!("{h}:{}", self.port) }
    }
}

fn tls_config() -> Arc<rustls::ClientConfig> {
    static CFG: OnceLock<Arc<rustls::ClientConfig>> = OnceLock::new();
    CFG.get_or_init(|| {
        let mut roots = rustls::RootCertStore::empty();
        // Prefer the device trust store so user-disabled CAs stay disabled.
        for dir in ["/apex/com.android.conscrypt/cacerts", "/system/etc/security/cacerts"] {
            let Ok(rd) = std::fs::read_dir(dir) else { continue };
            for e in rd.flatten() {
                if let Ok(data) = std::fs::read(e.path()) {
                    for der in pem_certs(&data) {
                        let _ = roots.add(der.into());
                    }
                }
            }
            if !roots.is_empty() {
                break;
            }
        }
        if roots.is_empty() {
            roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
        }
        #[allow(deprecated)] // ring lacks PQ key exchange; fine for a push stream
        let provider = Arc::new(rustls::crypto::ring::default_provider());
        Arc::new(
            rustls::ClientConfig::builder_with_provider(provider)
                .with_safe_default_protocol_versions()
                .expect("tls versions")
                .with_root_certificates(roots)
                .with_no_client_auth(),
        )
    })
    .clone()
}

/// DER certificates from PEM text (Android's cacerts files are PEM followed
/// by a human-readable dump).
fn pem_certs(data: &[u8]) -> Vec<Vec<u8>> {
    use base64::Engine;
    let text = String::from_utf8_lossy(data);
    let mut out = Vec::new();
    let mut rest = &text[..];
    while let Some(start) = rest.find("-----BEGIN CERTIFICATE-----") {
        let after = &rest[start + 27..];
        let Some(end) = after.find("-----END CERTIFICATE-----") else { break };
        let b64: String = after[..end].chars().filter(|c| !c.is_whitespace()).collect();
        if let Ok(der) = base64::engine::general_purpose::STANDARD.decode(b64) {
            out.push(der);
        }
        rest = &after[end..];
    }
    out
}

pub struct Conn {
    sock: TcpStream,
    tls: Option<rustls::ClientConnection>,
    pub inbuf: Vec<u8>,
    pub local_ip: Option<IpAddr>,
}

fn io_err(e: impl std::fmt::Display) -> io::Error {
    io::Error::other(e.to_string())
}

impl Conn {
    pub fn connect(u: &Url) -> Result<Conn, String> {
        let addrs: Vec<_> = (u.host.as_str(), u.port)
            .to_socket_addrs()
            .map_err(|e| format!("dns {}: {e}", u.host))?
            .collect();
        let mut last_err = String::from("no addresses");
        let mut sock = None;
        for a in addrs {
            match TcpStream::connect_timeout(&a, Duration::from_secs(15)) {
                Ok(s) => {
                    sock = Some(s);
                    break;
                }
                Err(e) => last_err = format!("connect {a}: {e}"),
            }
        }
        let sock = sock.ok_or(last_err)?;
        // Blocking with a timeout during the handshake; the poll loop takes over after.
        sock.set_read_timeout(Some(Duration::from_secs(20))).ok();
        sock.set_nodelay(true).ok();
        set_keepalive(&sock);
        let local_ip = sock.local_addr().ok().map(|a| a.ip());
        let mut c = Conn { sock, tls: None, inbuf: Vec::new(), local_ip };
        if u.tls {
            let name = rustls::pki_types::ServerName::try_from(u.host.clone()).map_err(|e| format!("server name: {e}"))?;
            let mut t = rustls::ClientConnection::new(tls_config(), name).map_err(|e| format!("tls: {e}"))?;
            while t.is_handshaking() {
                t.complete_io(&mut c.sock).map_err(|e| format!("tls handshake: {e}"))?;
            }
            c.tls = Some(t);
        }
        Ok(c)
    }

    pub fn fd(&self) -> RawFd {
        self.sock.as_raw_fd()
    }

    /// Switch to poll-driven mode (no read timeout).
    pub fn set_streaming(&self) {
        self.sock.set_read_timeout(None).ok();
    }

    /// One read from the socket. Ok(false) means the peer closed.
    pub fn fill(&mut self) -> io::Result<bool> {
        match &mut self.tls {
            None => {
                let mut b = [0u8; 8192];
                let n = self.sock.read(&mut b)?;
                self.inbuf.extend_from_slice(&b[..n]);
                Ok(n > 0)
            }
            Some(t) => {
                let n = t.read_tls(&mut self.sock)?;
                let st = t.process_new_packets().map_err(io_err)?;
                let avail = st.plaintext_bytes_to_read();
                if avail > 0 {
                    let start = self.inbuf.len();
                    self.inbuf.resize(start + avail, 0);
                    t.reader().read_exact(&mut self.inbuf[start..])?;
                }
                while t.wants_write() {
                    t.write_tls(&mut self.sock)?;
                }
                Ok(n > 0 && !(st.peer_has_closed() && avail == 0))
            }
        }
    }

    pub fn write_all(&mut self, d: &[u8]) -> io::Result<()> {
        match &mut self.tls {
            None => self.sock.write_all(d),
            Some(t) => {
                t.writer().write_all(d)?;
                while t.wants_write() {
                    t.write_tls(&mut self.sock)?;
                }
                Ok(())
            }
        }
    }

    /// Blocking: send an HTTP/1.1 request and parse the response head.
    /// Returns (status, lower-cased headers). Body bytes stay in `inbuf`.
    pub fn http_request(&mut self, req: &str) -> Result<(u16, Vec<(String, String)>), String> {
        self.write_all(req.as_bytes()).map_err(|e| format!("send: {e}"))?;
        let end = loop {
            if let Some(i) = find(&self.inbuf, b"\r\n\r\n") {
                break i;
            }
            if self.inbuf.len() > 64 * 1024 {
                return Err("response head too large".into());
            }
            if !self.fill().map_err(|e| format!("read: {e}"))? {
                return Err("closed during response head".into());
            }
        };
        let head = String::from_utf8_lossy(&self.inbuf[..end]).to_string();
        self.inbuf.drain(..end + 4);
        let mut lines = head.split("\r\n");
        let code = lines
            .next()
            .and_then(|l| l.split_whitespace().nth(1))
            .and_then(|c| c.parse().ok())
            .ok_or("bad status line")?;
        let headers = lines
            .filter_map(|l| l.split_once(':'))
            .map(|(k, v)| (k.trim().to_ascii_lowercase(), v.trim().to_string()))
            .collect();
        Ok((code, headers))
    }
}

pub fn find(h: &[u8], n: &[u8]) -> Option<usize> {
    h.windows(n.len()).position(|w| w == n)
}

/// Kernel TCP keepalive as a last-resort dead-peer detector. Its timers do not
/// wake a suspended device, so it costs nothing while asleep.
fn set_keepalive(s: &TcpStream) {
    let fd = s.as_raw_fd();
    let opts: [(libc::c_int, libc::c_int, libc::c_int); 4] = [
        (libc::SOL_SOCKET, libc::SO_KEEPALIVE, 1),
        (libc::IPPROTO_TCP, libc::TCP_KEEPIDLE, 600),
        (libc::IPPROTO_TCP, libc::TCP_KEEPINTVL, 60),
        (libc::IPPROTO_TCP, libc::TCP_KEEPCNT, 3),
    ];
    for (lvl, opt, val) in opts {
        unsafe {
            libc::setsockopt(
                fd,
                lvl,
                opt,
                &val as *const _ as *const _,
                std::mem::size_of::<libc::c_int>() as libc::socklen_t,
            )
        };
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn urls() {
        let u = parse_url("https://ntfy.sh/a,b/json?since=1").unwrap();
        assert!(u.tls && u.host == "ntfy.sh" && u.port == 443 && u.path == "/a,b/json?since=1");
        let u = parse_url("http://10.0.0.2:8080/x").unwrap();
        assert!(!u.tls && u.port == 8080 && u.host == "10.0.0.2");
        let u = parse_url("http://[::1]:81/x").unwrap();
        assert!(u.host == "::1" && u.port == 81 && u.host_header() == "[::1]:81");
        let u = parse_url("wss://push.services.mozilla.com").unwrap();
        assert!(u.tls && u.path == "/" && u.host_header() == "push.services.mozilla.com");
    }
}
