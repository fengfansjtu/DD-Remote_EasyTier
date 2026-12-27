<!-- SPDX-FileCopyrightText: 2026 ybblab -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Transport and remote use

[简体中文概览](../zh-CN/remote.md) · [Back to README](../../README.md)

## Host and controllers

The Android host runs its engine as Android shell and opens allowed apps on a separate virtual
display. The physical screen can stay locked. Wireless debugging, network debugging, Shizuku
and Root are ways to start the same engine. The Root path switches to shell at startup.

The host requires Android 13 or later. Text typed on the controller reaches the phone's cursor through
DD-Remote's own keyboard: text still being composed, such as pinyin, shows in the phone's field as it
changes, and finished Chinese, English, emoji and pasted long text are written in order, as if typed on
the phone. The engine switches to this keyboard when a remote session starts and switches back to the
owner's keyboard when it ends, or as soon as the owner types on the phone's own screen.

The owner starts and stops remote access from the Android app and can see the active session
through its notification. Controllers share one core and one set of pages across platforms.

![Android engine, virtual display and controller](../../assets/images/how-it-works.en.svg)

## Pairing and network paths

- **Local network.** Enable local access on the Android host. On the same Wi-Fi, scan the host's
  QR code or confirm the device verification code before entering a one-time pairing code.
- **Tailcat.** In Add device on Android, choose No sign-in and create a one-time invitation.
  Scan or paste it on the controller. Compare the short verification code on both devices and
  approve the request on Android. The controller can connect across networks without signing in.
  A public relay carries encrypted traffic when a direct connection is unavailable.
- **Tailscale account.** Sign in to the same account on both devices through the built-in client.
  The Android host admits devices owned by that account. Shared-in, tagged and other users'
  nodes are refused. Complete pairing and verify the host key on first connection.
- **EasyTier (optional).** Enter the same network name and secret on both devices, or create an
  invitation under Add device on Android and scan or paste the `ddremote://easytier?...` link on
  the controller to join and pair against the host's key. The invitation contains the network
  secret, so send it only to your own controller. EasyTier runs in userspace (`no_tun`, `smoltcp`)
  and denies access by default: the Android host opens only port 47820 to the network, a controller
  opens none, and neither forwards traffic for other members. The Tailscale and EasyTier helpers
  each use their own key to reach the host's local server, which tells the two apart.

The controller can recover after a network switch. **All connection methods share the same pairing trust**: controllers pin the Android host's TLS public key and pairing token rather than a single route, so once paired, Local network, Tailcat, Tailscale, and EasyTier reuse the same trust and access password. Connections automatically prefer Local network → direct WebRTC P2P → Tailcat / Tailscale / EasyTier encrypted relay. Direct and relayed paths may differ in latency and throughput.

![Local, direct and relayed connections](../../assets/images/network-paths.en.svg)

## Access and privacy

Enter the host's access password the first time you connect. On supported controllers,
choose **Enable device authentication** to use Face ID, Touch ID, Windows Hello or Android system
authentication automatically on subsequent connections. After cancelling, retry or select
**Use access password**. Manage each pairing in **Settings → Device authentication**.
Enabling it from settings requires the access password again.

Each unlock signs a one-time challenge locally. The host stores the public key. Biometric
data stays on the controller, and the controller does not save the access password.
Changing the password or revoking the pairing invalidates device authentication.
Unsupported controllers, including Linux, use the access password.

A second controller needs to confirm takeover before it can replace the active controller. The host
requires notifications while remote access is active and alerts the owner when a remote app
uses the camera, microphone or location.

The owner selects apps that can be launched remotely. Android may restrict capture of protected
content or playback, and app-to-app navigation follows the system's rules. Audio is scoped to
eligible app playback on the virtual display. The controller does not receive phone notifications
or a microphone stream from the phone.

Connection records stay on the Android device and can be exported by its owner. The apps
protect pairing and network state at rest. See [Security](../../SECURITY.md) for trust
boundaries, implementation references and vulnerability reporting.
