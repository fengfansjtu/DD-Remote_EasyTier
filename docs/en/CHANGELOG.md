<!-- SPDX-FileCopyrightText: 2026 ybblab -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Changelog

[简体中文](../zh-CN/CHANGELOG.md) · English

All notable changes to DD-Remote are recorded here. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and versions follow [Semantic Versioning](https://semver.org/).

## [0.5.1-easytier.1] - 2027-01-01

- Replaced the built-in EasyTier public nodes: five in China (two that only help devices connect directly, three that can also relay) and two overseas fallbacks that can relay. `tcp://183.230.36.171:11010` and `tcp://et1.fuis.top:11010` are gone from the list.
- Devices still on the old default nodes move to the new list after the update. Node lists you edited stay as they are.

## [0.5.1-easytier] - 2026-12-31

- Synced all new features and fixes from upstream DD-Remote 0.4.2, 0.5.0 and 0.5.1, listed under those versions below. Highlights are Remote Assist, app clones and secondary profiles, the redesigned Allowed Apps page, device nicknames, and switching back to a direct LAN connection when both devices rejoin the same Wi-Fi network.
- **Update both the host and controller apps.** If "Allow all apps" was on, it becomes an allowlist of your current apps. Apps installed later stay off until you turn them on.
- Paired controllers can use Remote Assist through EasyTier. One-time assist invitations without an account still go through Tailcat.
- Connections through EasyTier also try to switch back to the local network when both devices rejoin the same Wi-Fi network.
- Adapted to this edition's separate package name: during Remote Assist, the controller cannot operate the DD-Remote host app itself.
- Still embeds EasyTier v2.7.2. Existing EasyTier networks, pairings and the separate Android package IDs are unchanged (`versionCode` 15).

## [0.5.1]

- Added app clone and secondary-profile support: authorize and run app clones, work profiles, and private spaces independently with per-profile isolation for launch, input, audio, and privacy alerts (thanks to @dlushu in #41).
- Redesigned Allowed Apps: replaced "Allow all apps" with an explicit allowlist (existing allow-all settings migrate automatically; new installs stay off by default), with top-bar Select all, profile tabs, and cross-profile search.
- Virtual desktop and Task Manager now use corner icon badges to distinguish cloned, work, and private apps while keeping labels clean.

When upgrading from 0.5.0, updating the Android host alone is enough—0.5.0 controllers remain compatible. The iPhone/iPad IPA requires self-signing. Self-signed Windows and macOS installers may trigger system warnings, and the macOS package is not notarized by Apple.

## [0.5.0]

- Added Remote Assist mode alongside virtual-screen Remote Control, supporting initiation from either side and one-time accountless invitations for helping on the phone's real screen.
- Every assist session requires fresh on-device approval (zero frames beforehand) with view-only mode, instant pause, owner-touch priority, auto-end on lock, permission-free Dynamic Island and edge glow indicators, and separate assist logs.
- Protects the host app during assist sessions, strictly isolates physical and virtual video streams, and immediately clears grants on screen lock or device revocation.
- Refined UI and workflows across all platforms: added custom device nicknames, inline Control/Assist selection, a bottom-bar Home button, and unified visual styling.

When upgrading from 0.4.2, update both the host and controller apps. The iPhone/iPad IPA requires self-signing. Self-signed Windows and macOS installers may trigger system warnings, and the macOS package is not notarized by Apple.

## [0.4.2]

- The controller now tries to switch back to a direct LAN connection when both devices rejoin the same Wi-Fi network. If a paired wireless debugging connection drops, the host tries to reconnect and tells you when to connect to Wi-Fi, turn on wireless debugging, or pair again.
- Fixed taps and swipes failing on some Android devices when the physical screen was off. Fixed taps landing in the wrong place after the virtual screen changed size.
- Improved keyboard restoration when a session ends or disconnects unexpectedly. After you switch back to the phone keyboard, remote taps and swipes no longer change your keyboard selection.
- On devices with cloned apps or multiple users, DD-Remote launches apps in the host's Android profile. If an app fails to open, the controller explains why and refreshes the desktop state. If Android denies permission to create a virtual screen, DD-Remote explains the restriction and stops retrying.
- Improved Windows controller startup compatibility and added error messages and a diagnostic log to help troubleshoot crashes during startup.

When upgrading from 0.4.1, we recommend updating both the host and controller apps. The iPhone and iPad package requires self-signing. Windows and macOS may warn about or block self-signed installers. The macOS package is not notarized by Apple.

## [0.4.1-easytier.2] - 2026-12-28

- **The original Tailscale networking is back.** Signing in with Tailscale and pairing with Tailcat work as in upstream 0.4.1, and EasyTier is now an extra, optional method. Local network, Tailcat, Tailscale and EasyTier can all be on at once and share the same pairing. Existing EasyTier networks and pairings carry over; Tailscale and Tailcat start turned off.
- **Security fix, update both sides soon.** In 0.4.1-easytier.1 and earlier, a device that had joined your EasyTier network could reach services meant only for the device itself on the Android devices and controller computers in it, and could go through them to other devices on their local networks. An Android device now opens only DD-Remote's port to the network, a controller opens none, and neither forwards traffic for others.
- If you used this network to reach other services on the same device, such as SSH, that no longer works. Run EasyTier separately for them.
- After the controller changes networks, an EasyTier connection recovers in about 7 seconds instead of about a minute.
- Pairing with an EasyTier invitation waits until the Android device is online, and an address that failed to pair is no longer remembered.
- Fixed connecting by typing an address and pairing code inside an EasyTier network.
- The apps now show whether a connection comes through Tailscale or EasyTier. The iPhone and iPad controller offers Tailscale and Tailcat, but not EasyTier.
- The macOS package can now be built on an Intel or an Apple silicon machine. Either way it runs on both.

## [0.4.1-easytier.1] - 2026-12-28

- **Security fix, update soon.** 0.4.1-easytier pre-filled the same published EasyTier network name and secret for everyone. Anyone could join that network and possibly reach TCP services meant only for the device itself, on both the Android devices and the controller computers in it. Each Android device now generates its own random secret on first use, and neither side accepts the public secret any more.
- **If you kept the default secret, rejoin once.** After the update the host moves to a new random network and the controller leaves the public one. On the Android device, open Add a device › EasyTier, then scan the QR code or paste the invitation on the controller. If you use it across networks, make sure you can reach the Android device in person before updating. Networks with your own secret are not affected.
- Fixed the EasyTier configuration being silently replaced when Android Keystore could not read the saved secret. The host now keeps the network, tries again, and asks for the secret if it still cannot be read. It also reports when a secret cannot be stored securely instead of saving an empty one.
- Fixed the controller staying disconnected after its EasyTier process exited. It now retries on its own, and reconnects at once when the network returns or devices are refreshed.
- Fixed the controller hanging while saving the EasyTier configuration when the process exited right after starting.
- Fixed leftover background processes after saving the EasyTier configuration several times in a row.

## [0.4.1-easytier] - 2026-12-28

- Synced all upstream DD-Remote 0.4.1 improvements and fixes: unified route recovery and virtual LAN (100.64.0.0/10 & VPN) pairing, rolling presence probes, healthy active route preservation, wider WebRTC disconnect grace period, throttled resync keyframes and steadier weak-network quality adaptation, screen-off session and Root/Shizuku standby recovery, virtual display and keyboard binding fixes, audio recovery after engine changes or session unlock, stale host key handle recovery with clearer password save errors, Android profile isolation for audio/sensitive-access logs, Windows locale ID lookup fix, and v1/v2/v3 APK signature verification.
- Upgraded embedded userspace EasyTier helper (`easytier-helper`) from v2.7.1 to **v2.7.2** (stable): lower memory usage, staggered offline peer reconnect backoff, improved multi-interface QUIC/UDP reliability, proxy/QUIC resource leak fixes, and security hardening.
- Pre-filled default EasyTier network name and secret as `DD-Remote_EasyTier` across Host and Controller, while preserving China default public nodes, side-by-side Android package IDs (`versionCode` 12), and `fengfansjtu/DD-Remote_EasyTier` in-app updates.

## [0.4.1]

- Faster, more reliable Tailcat pairing and cross-network connections: caches the relay list, races dual relay candidates with clearer stage timing, avoids wasted retries after network switches, and redacts IP addresses in diagnostic logs.
- Stronger route recovery and steady weak-network video: preserves healthy active routes, unifies LAN/virtual LAN and Tailscale failover, widens the WebRTC disconnect grace period, throttles resync keyframes, and reduces quality oscillation.
- Fixed screen-off session and Root/authorization standby recovery, virtual display and keyboard binding edge cases, and audio recovery after engine changes or session unlock.
- Recovers stale host key handles with clearer password save errors, and isolates audio and sensitive-access reports by Android profile.
- Fixed Windows locale ID lookup for input languages, and enabled v1/v2/v3 APK signature verification for Android release builds.

When upgrading from 0.4.0, update both the host and controller apps. The iPhone and iPad package requires self-signing. Self-signed Windows and macOS installers may trigger system warnings, and the macOS package is not notarized by Apple.

## [0.4.0-easytier.1] - 2026-12-25

- Fixed Root authorization failing with "failed to switch to Android shell identity" (`EPERM` on `setgroups`) on Enforcing SELinux devices (e.g. Magisk): `shell_launcher` now switches uid/gid/groups and drops capabilities before writing `u:r:shell:s0` to `/proc/self/attr/current` and setting `NO_NEW_PRIVS`.

## [0.4.0-easytier] - 2026-12-25

- Synced all upstream DD-Remote 0.4.0 features and fixes: biometric / system authentication quick unlock (Face ID, Touch ID, Windows Hello, Android system authentication) with password fallback, screen-off tap/swipe fixes (`VirtualTouchGesture`), extended standby reconnection (ported pending-rebind recovery to `EasyTierManager`), improved out-of-order video handling and decoder recovery, and active session preservation across route switches.
- Preserved embedded EasyTier v2.7.1, China default public nodes, side-by-side Android package IDs (`versionCode` 10), and `fengfansjtu/DD-Remote_EasyTier` in-app updates.

## [0.4.0]

- Use Face ID, Touch ID, Windows Hello or Android system authentication on supported controllers. Enter your access password once and enable Device authentication. Future connections prompt automatically, with the access password always available as a fallback.
- Fixed taps and swipes failing on some Android devices with the screen off. Improved reconnection after extended standby.
- Improved out-of-order video handling and decoder recovery to reduce freezes when the network fluctuates or the window is resized.
- Preserve the active session when possible during route changes. Removed reordering and frame gap counters from the connection panel.

When upgrading from 0.3.3, update both the host and controller. Linux continues to use the access password. The iPhone and iPad package requires self-signing. Self-signed Windows and macOS packages may trigger system warnings. The macOS package is not notarized by Apple.

## [0.3.3-easytier] - 2026-12-22

- Synced all upstream DD-Remote 0.3.3 fixes and improvements: fixed cold-start crashes, lost pairings after reboot, access password setup/change failures, and Root/Shizuku engine launch issues with clearer guidance when Wireless debugging is off.
- Improved streaming smoothness and decoder recovery; Android 14 and later now prefer a virtual touchscreen for more reliable locked-screen touch handling.
- Fixed Windows proxy blank screens and touch-screen PC layout detection; added multi-window support on the Android controller, manual IP pairing for routed/virtual LANs, and active route display in the bottom bar.

## [0.3.3]

- Fixed cold-start crashes, lost pairings after reboot, access password setup/change failures, and Root/Shizuku engine launch issues on affected devices, with clearer guidance when Wireless debugging is off.
- Improved streaming smoothness and decoder recovery; Android 14 and later now prefer a virtual touchscreen for more reliable locked-screen touch handling.
- Fixed Windows proxy blank screens and touch-screen PC layout detection; added multi-window support on the Android controller, manual IP pairing for routed/virtual LANs, and active route display in the bottom bar.

When upgrading from 0.3.2, update both the host and controller apps. The iPhone and iPad package requires self-signing. Self-signed Windows and macOS installers may trigger system warnings, and the macOS installer has not been notarized by Apple.

## [0.3.2-easytier] - 2026-12-19

- Synced all upstream DD-Remote 0.3.2 improvements: improved reachability while locked or in Doze sleep (including EasyTier Doze rebind and battery exemption prompts), fixed virtual desktop / black screen and Task Manager force-stop behavior, hardened key forwarding / Network ADB / proxy CSP / Wi-Fi reattach boundaries, and improved Unpair, wallpaper picking, H.264 high-refresh/foldable/tablet compatibility, WebView layout, and audio reconnect.
- Pointed in-app update checks (`release.json`), GitHub Releases links, and source links across Android Host and all Controllers to `https://github.com/fengfansjtu/DD-Remote_EasyTier`, with native `-easytier` version support and automated `release.json` generation in GitHub Actions.

## [0.3.2]

- Improved reachability while locked or in Doze sleep: the Android host stays reachable across idle periods and recovers video cleanly when woken.
- Fixed cases where the remote view stayed on the virtual desktop or went black after opening an app; closing an app from Task Manager now also force-stops it on the host.
- Hardened security boundaries: restricted forwarded key events to safe typing and editing keys, isolated the Network ADB keypair from Wireless debugging, enforced strict proxy response header checks, and strengthened Wi-Fi reattach verification.
- Improved cross-platform and device compatibility: fixed Unpair confirmation across all controllers, custom wallpaper picking on Android and macOS, high-refresh/foldable/tablet H.264 encoding and software-decode fallback, older WebView layouts, and audio resume after reconnect.

When upgrading from 0.3.1, update both the host and controller apps. The iPhone and iPad package requires self-signing. Self-signed Windows and macOS installers may trigger system warnings, and the macOS installer has not been notarized by Apple.

## [0.3.1-easytier] - 2026-12-14

- Replaced Tailscale (`tsnet` / Tailcat) with embedded userspace EasyTier v2.7.1 (`no_tun`, `smoltcp`) across Android Host, Android Controller, and desktop controllers.
- Side-by-side Android package IDs (`com.ybblab.ddremote.easytier` for Host and `com.ybblab.ddremote.controller.easytier` for Controller) so APKs install alongside official DD-Remote without overwriting it.
- Default Mainland China EasyTier public nodes (`tcp://183.230.36.171:11010`, `tcp://et1.fuis.top:11010`, `tcp://easytier.weiai.org.cn:11010`, `wss://bja-etpbc.teleseon.cn`) with automatic migration away from retired upstream nodes.

## [0.3.1]

- Paired devices show more accurate online status. The controller verifies the device and checks for a working route before connecting.
- The controller tries to recover automatically when video is missing, frozen, or unexpectedly black.
- Improved remote Pinyin input, text selection, and cursor movement. Tap a remote text field to open the iPhone or iPad keyboard.

When upgrading from 0.3.0, update both the Android host and the controller. The iPhone and iPad package requires self-signing. The self-signed Windows and macOS installers may trigger system warnings. The macOS installer has not been notarized by Apple.

## [0.3.0]

- **Automatic online status for paired devices.** The controller checks when you open it, return to it, or regain network access. Each device updates as soon as it responds. You can select Connect while the check is in progress.
- **Faster first picture and automatic recovery after network changes.** The app prefers a direct connection when both devices are on the same Wi‑Fi network. After a switch between Wi‑Fi and mobile data, it keeps a working direct connection or tries to re-establish it within the current session. Tailcat reconnects sooner after detecting a network change, and the iPhone controller now detects network changes as they happen.
- **Smoother video and more responsive touch on weak connections.** The controller lowers the frame rate and bitrate during repeated latency spikes and raises them gradually as the connection stabilizes. If video stalls, it can switch to a fallback while touch continues over a working direct connection.
- **Type directly into Android apps.** Remote input supports live Pinyin composition, emoji, and pasting long text. The host restores your usual keyboard when the session ends. Touch responds sooner when opening apps, and failures show a clearer reason.
- **Clearer pairing, connection status, and access password verification.** Both devices show the signed-in Tailscale account and network. The host indicates when it is waiting for approval or reconnecting. You can switch to screen lock verification if the system prompt does not appear. Fixed a premature disconnect when access password verification took too long.

When upgrading from 0.2.2, update both the host and the controller. The host requires Android 13 or later and supports 64-bit `arm64-v8a` and `x86_64` devices. The iPhone and iPad package requires self-signing. Self-signed Windows and macOS installers may trigger system warnings. The macOS installer has not been notarized by Apple.

## [0.2.2] - 2026-12-09

- More reliable connections: the controller reconnects after the Android device idles, sleeps, or reopens DD-Remote.
- If the host loses access, the controller asks you to re-authorize, and the picture returns once you do.
- Fixed the controller layout breaking on some Windows computers.
- Offline devices can still be tried, with tips when the connection fails.
- Remote turns on when host setup finishes. Update the host and controller together.

## [0.2.1] - 2026-12-08

- The controller shows a device online after the host confirms the existing pairing. After clearing the host app's data, the old pairing shows as offline. Pair again to resume access.
- Improved recovery after locking, unlocking, and switching networks. Reconnecting resynchronizes the virtual desktop, and failed or timed-out app launches show a message. Improved video recovery on foldable devices.
- Fixed video, audio, and input issues across controller platforms. Windows, macOS, and Linux show core startup errors. Windows can use a specified writable data directory.
- The Windows and macOS controllers can open the official releases page for a manual update if publisher verification fails. Both packages retain the ybblab self-signed certificate, which may trigger system warnings. The macOS package has not been notarized by Apple.
- Update the host and controller together. The Android host APK supports `arm64-v8a` and `x86_64`. Devices that can only run 32-bit apps should stay on `0.2.0`. The iPhone and iPad package requires self-signing.

## [0.2.0]

- Added Tailcat for remote access across networks without signing in. Scan a QR code or paste a one-time invitation, then have the Android device owner verify and approve the pairing.
- Simplified Add device and first-time setup on the Android host. The Mac controller can scan with the system camera or read QR codes from screenshots and photos.
- Improved video quality adjustment on Tailcat relays and recovery from frozen frames. Fixed an issue that could make the virtual display unresponsive after the Android host locked.

## [0.1.0] - 2026-12-05

The first public release of DD-Remote. Install Host on the Android 13+ phone you want to control and
Controller on the device you use to control it. The iPhone and iPad package requires self-signing.

### Added
- Over Tailscale the phone lets through only devices signed in as the same user. Other members of a shared
  tailnet, nodes shared in from another tailnet and tagged nodes are turned away before reaching the app, and the
  attempt shows in the log and as a security alert.
- Check for stable GitHub Releases from Settings › About on the Android host and every controller, with localized
  release notes, download progress and a verified package for the current platform.
- Controllers for Windows, Linux, Android and iOS beside macOS, all running one core and showing the same pages:
  the core (Tailscale, phone tunnels, sealed state, the app's own pages) runs as a program next to the desktop
  windows and is linked in as a library on Android and iOS; each platform adds only a thin window (WebView2,
  WebKitGTK, Android WebView, WKWebView). Windows Hello, the Android screen lock and Face ID unlock the page's
  lock; system Back works on Android. Release files for the Windows, Linux and Android controllers.
- Controllers are named `dd-remote-ctl-<platform>-<name>` on the tailnet, so phones and controllers never mix in
  the phone list; a Mac controller signed in before takes the new name when it starts.
- Owner protection on the phone: remote only runs while its notifications can be shown. Turning off DD-Remote's
  notifications, or its session, security or privacy channel, stops remote at once and logs why; the session
  notification comes back if swiped away and still shows on a lock screen that hides notification content.
- A notification and a log entry each time an app on the virtual screen uses the camera, microphone or location,
  live while the use lasts (with Close app and Stop remote) and then kept as a record of how long it lasted.
- Security and activity notifications stand on their own, fully expanded and time-stamped, instead of being folded
  into one bundle.
- The connection log, the list of paired devices and the Wireless debugging key are encrypted at rest with
  AES-256-GCM under keys held in Android Keystore (TEE or StrongBox); earlier unencrypted copies are erased.
- The embedded Tailscale state (node and machine keys, login) is encrypted at rest on the phone (Android
  Keystore) and on the desktop (macOS Keychain, Windows DPAPI, Linux Secret Service), and so are the desktop's
  pairing tokens. Earlier clear copies are erased, so the phone and the desktop sign in to Tailscale and pair once
  more after updating.
- The embedded Tailscale nodes no longer upload logs to Tailscale's log server.
- Android host: use the phone's apps from other devices on a separate virtual screen while the phone stays
  locked; a home screen of its own with search and pages of apps; choose which apps controllers may open.
- Four ways to get the shell identity the engine needs: wireless debugging, network debugging, Shizuku and Root.
- A guided setup on the phone, and a home page with the session's running time, connected controllers and
  their routes.
- Pairing with a single-use code or QR code; each controller can be removed at any time.
- Built-in Tailscale on the phone and in the desktop app: sign in once and reach the phone from anywhere,
  with no Tailscale app and no server of ours.
- The fastest route by itself: the same Wi-Fi directly, WebRTC point to point, or Tailscale; reconnects by
  itself when the network changes.
- macOS controller: a phone list, a window that takes the phone's shape, switching between phones, and clear
  connecting, retrying and error states.
- Controller page: multi-touch, trackpad scrolling and pinch, edge swipes, a keyboard line for any input method
  including Chinese, picture quality presets, screen size and orientation, and live latency, frame rate and
  bitrate.
- Portrait keeps the phone's own sizes; landscape switches to common tablet sizes so apps use their large-screen
  layouts.
- Virtual desktop wallpapers: four quiet presets (Morning mist, Terracotta, Pine shade, Night reading) that keep
  text on an even ground, plus up to six of your own pictures, sent from the controller.
- A one-time note explaining the virtual desktop, with Got it and Don't show again.
- Network changes restart the WebRTC path in place instead of starting over, and the route shows whether it is
  the local network or a direct Internet path.
- Devices are named "Name (Model)" on both ends, such as "Y (MacBook Air)"; the desktop app's home card shows this
  computer and small phones in each Android device's wallpaper instead of Tailscale host names.
- Clear all in Task manager closes the panel at once.
- A sign-in style access password page that names the device being opened; the desktop app's home card offers
  the Android device to continue with, and its settings open with this computer.
- The settings card shows one status, such as "Connected · Stable", and the live route; All Android devices moves
  under it, and the bar's switch button becomes Lock (the access password again, or Touch ID / the login password
  in the desktop app).
- The controller draws the virtual desktop itself while the Android device shows it, so it stays sharp at any
  network quality and uses no video bandwidth; installing, removing or updating an app refreshes the list.
- The drawn desktop has an Icons or List layout (Settings › Virtual desktop): List files apps A to Z (Chinese names
  by pinyin initial) in glass rows with an index; Icons shows a "More apps" hint when apps continue below.
