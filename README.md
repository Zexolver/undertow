# Undertow

A libre [UnifiedPush](https://unifiedpush.org) distributor for Android, in the
spirit of gCompat-UP but without Google. It uses Shizuku (or any compatible
fork) or root so that **neither Undertow nor your apps need to stay running**
to receive push notifications.

gCompat-UP gets its efficiency from Play Services, which holds one push
connection with system privileges. Undertow does the same job with libre parts:

| | gCompat-UP | ntfy app / most distributors | **Undertow** |
|---|---|---|---|
| Transport | Google FCM | ntfy / own server | ntfy (ntfy.sh or self-hosted) |
| Libre network | ✗ | ✓ | ✓ |
| Distributor app must stay alive | no (Play Services does it) | yes, foreground service | **no** |
| Doze exemption needed | — | yes (user dialog) | **no** (daemon uid < 10000) |
| Can wake background-restricted apps | yes (FCM high priority) | no | **yes** (temp allowlist) |

## How it works

```
 ntfy server ──one TLS stream (all topics)──▶ undertowd   (shell uid via Shizuku, or root)
                                               │  cmd deviceidle tempwhitelist <app>
                                               │  cmd activity broadcast → Undertow
                                               ▼
                         Undertow receiver (wakes for ~ms) ──UnifiedPush MESSAGE──▶ app
```

* **`undertowd`** is a small Rust binary (rustls, no OpenSSL), about 1 MB,
  shipped inside the APK. Undertow starts it through whatever
  Shizuku-compatible server is present (Shizuku, Shizuku+, Shizuku Next,
  Porter, Stellar, Sui, …) or through `su`. Only the generic Shizuku binder
  protocol and its UserService API are used. No manager package is
  hardcoded.
* It runs as uid 2000 (shell) or 0 (root). Doze's network firewall and the
  cached-app freezer only apply to app uids (≥ 10000), so the single
  connection survives deep sleep without a foreground service or a
  battery-optimisation exemption.
* All registered apps share **one** ntfy JSON stream. It reconnects with
  `since=` so messages that arrive while offline are fetched afterwards.
* When a push arrives, the daemon temp-allowlists the target app (as Play
  Services does for high-priority FCM). It then sends one explicit broadcast to
  Undertow, which hands the still-encrypted payload to the app as a UnifiedPush
  `MESSAGE`. No process stays awake afterwards.
* **Wake only on push** (per app, optional) background-restricts an app
  (`RUN_ANY_IN_BACKGROUND ignore` + the *restricted* standby bucket). The app
  stops running its own polling and sync in the background and is woken only by
  its push messages. This is where most of the battery saving comes from for
  chatty apps.
* As root, the daemon also uses a wake-up `CLOCK_BOOTTIME_ALARM` watchdog
  (default every 15 min) and kernel wakelocks while forwarding. Under Shizuku
  (shell uid) neither is permitted, so stale connections are only noticed when
  the device wakes for another reason. Messages are never lost, because ntfy
  keeps them and the daemon resumes with `since=`.

The app itself has **no INTERNET permission**. Only the daemon talks to the
network. The daemon → app channel is protected by `android.permission.DUMP`,
which only shell, root and the system hold, so other apps cannot inject fake
pushes.

## Setup

1. Install a Shizuku-compatible server and start it (preferably with autostart
   on boot), **or** have root.
2. Open Undertow → choose *Shizuku-compatible* (and grant permission) or *Root*.
3. Keep `https://ntfy.sh` or enter your own ntfy server, optionally with an
   `Authorization` header value (`Bearer tk_…`). Turn on *Run push daemon* →
   *Save & apply*.
4. In each UnifiedPush app (Tusky, Element/SchildiChat, FluffyChat, Fedilab,
   Molly, …) choose Undertow as the distributor.
5. Optionally turn on *Wake only on push* for those apps.

After a reboot the daemon is restarted automatically. With root this happens
at boot. With Shizuku it happens as soon as the server starts and hands
Undertow its binder.

### Battery notes

* ntfy.sh sends a keepalive every 45 s. On a self-hosted server you can raise
  `keepalive-interval` (and start undertowd with a matching `--stale-s`) for
  fewer radio wake-ups.
* Topics follow ntfy's UnifiedPush format (`up` + 12 random characters). This
  is required for ntfy.sh's subscriber-based rate limiting.

## Install with Obtainium

Add `https://github.com/Zexolver/undertow` and enable **Include prereleases**.

## Building

Needs Rust with the Android targets, `cargo-ndk`, the Android SDK/NDK and JDK 17+.

```sh
./build-daemon.sh            # cross-compiles undertowd into app/src/main/jniLibs
./gradlew assembleDebug
```

`./release.sh` builds a signed APK and publishes a GitHub pre-release.
Signing reads `keystore.properties`, which is kept out of git.

Test the daemon on a desktop against a real server (`--dry-run` prints the
`cmd` calls instead of running them):

```sh
cd daemon && cargo run -- --server https://ntfy.sh --forward x/.R --sub upABCDEFGHIJKL=com.example --dry-run
```

## Status

Early test builds. The daemon has been verified end-to-end against ntfy.sh on
a desktop. The Android side is waiting for on-device testing.

## Licence

GPL-3.0-or-later.
