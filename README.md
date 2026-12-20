# Undertow

A libre [UnifiedPush](https://unifiedpush.org) distributor for Android, in the
spirit of gCompat-UP but without Google. It uses Shizuku (or any compatible
fork) or root so that **neither Undertow nor your apps need to stay running**
to receive push notifications.

gCompat-UP gets its efficiency from Play Services, which holds one push
connection with system privileges. Undertow does the same job with libre parts:

| | gCompat-UP | Typical distributor (ntfy app, Sunup, …) | **Undertow** |
|---|---|---|---|
| Push service | Google FCM | ntfy / Mozilla push | **Mozilla push** or **ntfy** (ntfy.sh / self-hosted) |
| Libre | ✗ | ✓ | ✓ |
| Distributor app must stay alive | no (Play Services does it) | yes, foreground service | **no**, not even a notification |
| Doze exemption prompt | — | yes | **no** (daemon uid < 10000) |
| Can wake background-restricted / force-stopped apps | yes | no | **yes** |

## How it works

```
 push service ──one TLS connection, all apps──▶ undertowd   (shell uid via Shizuku, or root)
                                                 │  cmd deviceidle tempwhitelist <app>, Undertow
                                                 │  cmd activity broadcast → Undertow
                                                 ▼
          Undertow (≈5 s, silent foreground) ──binds RAISE_TO_FOREGROUND, MESSAGE──▶ app
```

* **`undertowd`** is a small Rust daemon (about 1 MB, about 4.5 MB RSS on the
  device, rustls). Undertow starts it through whatever Shizuku-compatible
  server is present (Shizuku, Shizuku+, Shizuku Next, Porter, Stellar, Sui, …)
  or through `su`. Only the generic Shizuku binder protocol and its
  UserService API are used; no manager package is hardcoded.
* It runs as uid 2000 (shell) or 0 (root). Doze's network firewall and the
  cached-app freezer only apply to app uids (≥ 10000), so the connection
  survives deep sleep without a foreground service.
* **One thread, one `poll()` loop, no timers of its own.** It waits on:
  * the push socket;
  * an rtnetlink socket, so it **reconnects the moment the network changes**
    instead of waiting for a timeout;
  * a staleness timer. As root this is a `CLOCK_BOOTTIME_ALARM` that can wake
    the device, re-armed on every packet so it only fires after real silence.
    It then probes the link (WebSocket ping) instead of blindly reconnecting;
  * a secret-authenticated loopback control socket for the app.
* When a push arrives, the daemon temp-allowlists the target app and Undertow
  (as Play Services does for high-priority FCM). It then sends one explicit
  broadcast to Undertow, which hands the still-encrypted payload to the app as
  a UnifiedPush `MESSAGE`.
* As the UnifiedPush spec (AND_3) asks, Undertow **raises the app to the
  foreground** while delivering. It runs a short foreground service, binds the
  app's connector `RAISE_TO_FOREGROUND` service and keeps that binding for 5 s
  after the last message, as gCompat-UP does. In that window the app has
  network even in Doze and may start its own foreground service. Apps such as
  Fluxer need this to fetch avatars and images for their notifications.
  The service's notification is deferred, so it is never shown for a 5 s run.
* **Wake only on push** (per app, optional) background-restricts an app
  (`RUN_ANY_IN_BACKGROUND ignore` + the *restricted* standby bucket). Its own
  polling and syncing stop, and it is woken only by its push messages.

### Push services

* **Mozilla push (default).** The libre autopush service behind Firefox, also
  used by the Sunup distributor. Measured behaviour: it pings an idle
  connection once, after 300 s, and then stays silent. Undertow therefore
  treats silence as normal. After 15 minutes without traffic it sends one tiny
  WebSocket ping, and it reconnects only if that goes unanswered for 15 s. On
  an idle phone that is about 4 small exchanges per hour, compared with 80 for
  ntfy.sh's 45 s keepalive. Messages sent while the phone is offline are
  stored by the server and delivered on reconnect.
* **ntfy:** ntfy.sh or your own server (optionally with an `Authorization`
  header). Reconnects resume after the last message ID, so nothing is lost or
  delivered twice.

### Root vs Shizuku

Both modes get the same delivery path, network monitor and restriction
features. Root additionally gets:

* the wake-up alarm watchdog;
* kernel wakelocks held only while handling a packet. They auto-expire, and
  the emulator tests check that they are released.

In Shizuku (shell) mode the daemon cannot set wake-up alarms. A Doze-friendly
inexact app alarm (about every 30 min) pokes it over loopback instead, and
restarts it if it died. As root that alarm is only a rare health check.

If the Shizuku-compatible server restarts (e.g. Wireless Debugging toggled),
Undertow notices when the server hands it a new binder and restarts the daemon
immediately.

## Tested

On an Android 15 emulator, using the real Shizuku server (started via adb, so
the daemon runs as uid 2000), root via `adb root`, and the official
UnifiedPush example app:

* registration and endpoint delivery, for both Mozilla push and ntfy, and
  switching between them;
* real RFC 8291 WebPush messages delivered with Undertow **force-stopped**;
* delivery in **deep Doze** with the target app force-stopped and
  background-restricted ("Wake only on push"), in both shell and root mode;
* raise to foreground: the app's uid sits in `FOREGROUND_SERVICE` state for
  about 5 s after each push, also in deep Doze with "Wake only on push" on, and
  no Undertow notification is ever posted;
* reconnect within about 2 s of the network coming back, triggered by
  netlink;
* daemon auto-start when the Shizuku server comes up while Undertow is not
  running;
* offline messages delivered on reconnect; no duplicates after restarts.

## Setup

1. Install a Shizuku-compatible server and start it (preferably with autostart
   on boot), **or** have root.
2. Open Undertow and choose *Shizuku-compatible* (then tap *Grant Shizuku*)
   or *Root*.
3. Pick a push service (Mozilla push is the default), turn on *Run push
   daemon* and tap *Save & apply*.
4. In each UnifiedPush app (Tusky, Element/SchildiChat, FluffyChat, Fedilab,
   Molly, …) choose Undertow as the distributor.
5. Optionally turn on *Wake only on push* for those apps.

The app needs the INTERNET permission only for the loopback control socket
(127.0.0.1). All push traffic is handled by the daemon. The daemon → app
channel is protected by `android.permission.DUMP`, which only shell, root and
the system hold, so other apps cannot inject fake pushes.

## Install with Obtainium

Add `https://github.com/Zexolver/undertow` and enable **Include prereleases**.

## Building

Needs Rust with the Android targets, `cargo-ndk`, the Android SDK/NDK and JDK 17+.

```sh
./gradlew assembleDebug      # also cross-compiles undertowd (preBuild hook)
```

`./release.sh` builds a signed APK and publishes a GitHub pre-release.
Signing reads `keystore.properties`, which is kept out of git.

Desktop test against the real services (`--dry-run` prints the `cmd` calls
instead of running them; `--verbose` logs pings):

```sh
cd daemon && UNDERTOW_SECRET=0123456789abcdef cargo run -- --forward x/.R --dry-run --verbose
```

`tools/ui.py` (adb UI driver) and `tools/webpush_send.py` (RFC 8291 sender)
are what the emulator tests use.

## Licence

GPL-3.0-or-later.
