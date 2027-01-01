<!-- SPDX-FileCopyrightText: 2026 ybblab -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

<div align="center">

<img src="../../design/logo-mark.svg" alt="DD-Remote (EasyTier Edition)" width="84" />

# DD-Remote (EasyTier Edition)

**A fork of [`ybblab/DD-Remote`](https://github.com/ybblab/DD-Remote) that keeps its Tailscale and Tailcat networking and adds embedded [EasyTier v2.7.2](https://github.com/EasyTier/EasyTier) as another option.**<br />
Choose how to connect · No root required · Leaves your VPN slot free · Installs side-by-side with official DD-Remote

[Download Releases](https://github.com/fengfansjtu/DD-Remote_EasyTier/releases) · [Upstream (ybblab/DD-Remote)](https://github.com/ybblab/DD-Remote)

[![License](https://img.shields.io/badge/license-Apache--2.0-2563EB?style=flat-square)](../../LICENSE)
![Mesh](https://img.shields.io/badge/mesh-Tailscale_%2B_EasyTier_v2.7.2-0EA5E9?style=flat-square)
![Host](https://img.shields.io/badge/host-Android_13%2B-22A06B?style=flat-square)
![Controller](https://img.shields.io/badge/controller-macOS_%C2%B7_Windows_%C2%B7_Linux_%C2%B7_Android_%C2%B7_iOS-16181D?style=flat-square)

[简体中文](../../README.md) · **English**

<br />

<img src="../../assets/images/host-home.zh.png" width="250" alt="Android Host" />&nbsp;&nbsp;&nbsp;&nbsp;<img src="../../assets/images/controller-home.zh.png" width="250" alt="Virtual desktop in the Controller" />

</div>

## Key Differences from Upstream DD-Remote

This repository has the same features as upstream 0.5.1, including Tailscale sign-in and Tailcat pairing. It adds an optional **EasyTier** network and installs side by side with the official apps:

| Aspect | Upstream (`ybblab/DD-Remote`) | This Fork (`DD-Remote_EasyTier`) |
| --- | --- | --- |
| **Across networks** | Tailscale account, Tailcat without an account | Tailscale account, Tailcat, and optionally **EasyTier v2.7.2** (`easytier-helper`, userspace only) |
| **Your own network** | – | EasyTier needs no account, only the same network name and secret on both devices |
| **Relays** | Tailscale DERP | Same; EasyTier starts with **4 public nodes in Mainland China**, which you can replace with your own |
| **Side-by-Side Android IDs** | `com.ybblab.ddremote` / `com.ybblab.ddremote.controller` | Isolated IDs `com.ybblab.ddremote.easytier` / `com.ybblab.ddremote.controller.easytier` — **coexists without overwriting official APKs** |
| **Release Automation** | Upstream manual release workflow | Automated GitHub Actions builds for **Android / Linux (`x86_64` & `aarch64`) / Windows (`x64`) / macOS (Universal)** |

## Choose how to connect

Open Add device on both sides and choose the same method. Several methods can be on at once, and they share one pairing.

| Method | Good for | You need |
| --- | --- | --- |
| Local network | Both devices on the same Wi-Fi | A QR code or 6-digit code |
| Tailcat | Across networks without an account | A one-time invitation, confirmed on both devices |
| Tailscale | Across networks with a Tailscale account | The same account on both devices |
| EasyTier | Across networks on your own network or nodes | The same network name and secret on both devices |

The iPhone and iPad controller does not include EasyTier. Use one of the other methods there.

## EasyTier setup (optional)

1. **Configure matching network credentials**: On both **Host** and **Controller**, set the exact same:
   - **Network Name**
   - **Network Secret** (the Host generates a random one on first use, and scanning or pasting its invitation copies it to the Controller; you can also set your own strong secret)
2. **Built-in default public nodes** (ready out of the box, or replace with your self-hosted `easytier-core` peers):
   - China, help the two devices connect directly but do not relay: `wss://bja-etpbc.teleseon.cn`, `wss://et.w0m.top`
   - China, can relay: `txt://net.qicwken.top`, `txt://et.lctn.cc.cd`, `tcp://easytier.weiai.org.cn:11010`
   - Overseas, can relay, as a fallback: `ws://161.33.207.13:51011`, `tcp://225284.xyz:11010`
3. **Pair and connect**: Once both devices join the same EasyTier network, pair using the security verification code, one-time pairing code, and access password as usual.
4. **What members can reach**: The Android device opens only DD-Remote's port (47820) to the network. A controller opens none, and neither forwards traffic for other members.

## Features

- **Remote access with the phone locked.** Apps run on an isolated virtual display while the physical screen stays dark and media audio stays off the phone’s speakers.
- **Remote Assist mode.** Works alongside the virtual display to help family or friends on their real screen, supporting initiation from either side and one-time accountless invitations, with a permission-free Dynamic Island, edge glow, View-only mode, instant pause, and owner-touch priority.
- **No root required.** Choose wireless debugging, network debugging, Shizuku, or root.
- **Only the apps you allow.** Apps you leave unselected are neither streamed nor available for remote input.
- **Direct connections when available.** Connect over the same Wi-Fi network, peer-to-peer over the internet with WebRTC, or through an encrypted relay.
- **Leaves your VPN slot free.** Tailscale and EasyTier are built into the app, so there is no separate VPN app and no DD-Remote account.
- **One interface across five platforms.** The Controller shares the same web UI across macOS, Windows, Linux, Android, and iOS, with custom device nicknames and a bottom-bar Home shortcut.

## How it works

<p align="center"><img src="../../assets/images/how-it-works.zh.svg" width="880" alt="Input and video paths between the Controller and Android Host" /></p>

<p align="center"><img src="../../assets/images/network-paths.zh.svg" width="880" alt="Three network paths, from same-Wi-Fi and peer-to-peer connections to an encrypted relay" /></p>

The Host runs the engine as Android’s shell user to create a virtual display, encode video in hardware, and inject input. Across networks, the built-in Tailscale (`tsnet`) or EasyTier (`easytier-helper`) lets the devices find each other. Both run in userspace, create no network interface and leave the system VPN alone. Video and input are end-to-end encrypted between the devices. See the [architecture guide](../en/remote.md).

## Security

- Pairing requires checking the security verification code, entering a one-time pairing code, and verifying the access password.
- Five consecutive incorrect passwords automatically remove the Controller.
- Tailscale sign-in state, the EasyTier secret and connection tokens are encrypted on the device and never appear in command-line arguments.
- Devices in the same EasyTier network can reach only DD-Remote's port, and still need pairing and the access password.
- Remote Assist requires fresh on-device approval every time (zero frames beforehand), protects the DD-Remote host app during sessions, strictly isolates physical and virtual video streams, and destroys grants immediately on screen lock or device revocation.
- A persistent notification on the phone lets you disconnect with one tap; dismissing it stops remote access.
- Remote Control, Remote Assist, and sensitive permission logs are encrypted on the phone and cannot be edited or deleted.

See [SECURITY.md](../../SECURITY.md) for vulnerability reporting.

## Download and install

| Device | Package | Installation |
|---|---|---|
| Host phone · Android 13+ | Host Android APK | Grant access and choose the apps you want to use remotely |
| Android 8+ controller | Controller Android APK | Install the controller APK |
| iPhone or iPad · iOS or iPadOS 16+ | No IPA in the releases here | [Build from source and sign it yourself](../en/ios-install.md) |
| Windows x64 | Controller EXE | Run the per-user installer |
| Mac | Controller Universal DMG | Drag the app to Applications |
| Linux | Controller x86_64 or aarch64 archive | Extract and run `./install.sh` |

Self-signed Windows and macOS packages may trigger system warnings. The Mac app is not notarized by Apple. Update both apps using packages signed by the same signer as your previous installation. See the [changelog](../en/CHANGELOG.md).

## Getting started

1. Download release packages from [Releases](https://github.com/fengfansjtu/DD-Remote_EasyTier/releases) (`com.ybblab.ddremote.easytier` for Android Host, `com.ybblab.ddremote.controller.easytier` for Android Controller, plus Windows/macOS/Linux desktop packages).
2. Grant wireless debugging / Shizuku permissions on the Host, then choose the same method under Add device on both sides and pair. On iOS, [self-signing is required](../en/ios-install.md).
3. Tap a device in the Controller to choose **Remote control** or **Remote assist** inline and set custom nicknames, or create a one-time accountless assist invitation directly on the Host phone.
4. After the first password unlock, enable Device authentication to use Face ID, Touch ID, Windows Hello or Android system authentication automatically. Choose **Use access password** to switch back. Linux uses the access password.
5. Manage each pairing in **Settings → Device authentication**. Biometric data stays on the controller. Changing the password or revoking the pairing invalidates the authorization.

## Building from source

```sh
scripts/build-tsnet.sh                                    # Embedded Tailscale (Android Host)
scripts/build-easytier.sh                                 # Embedded EasyTier (desktop + Android ABIs)
host/android/gradlew -p host/android :app:assembleDebug   # Android Host
scripts/build-android-controller.sh debug                 # Android Controller
scripts/build-linux.sh                                    # Linux Controller
scripts/build-macos.sh                                    # macOS Controller
```

See the [build guide](../en/build.md) for other platforms and tests.

| Directory | Contents |
| --- | --- |
| `easytier-helper/` | Userspace EasyTier v2.7.2 mesh helper (shared by Host & Controller) |
| `host/android/` | Host app, engine, virtual desktop, embedded Tailscale and EasyTier |
| `controller/web/` | Control page shared by all Controllers |
| `controller/core/` | Shared Go core with embedded Tailscale; also runs `easytier-helper` |
| `controller/*/` | Platform-specific window shells (Android / iOS / Linux / macOS / Windows) |
| `design/` | Brand assets and shared styles |

## Acknowledgements & License

- Upstream project: [ybblab/DD-Remote](https://github.com/ybblab/DD-Remote)
- Networking: [Tailscale](https://github.com/tailscale/tailscale) · [EasyTier/EasyTier](https://github.com/EasyTier/EasyTier)
- Changelog: [English](../en/CHANGELOG.md) · [简体中文](../zh-CN/CHANGELOG.md)
- License: [Apache-2.0](../../LICENSE) · [Third-party notices](../../NOTICE)

Tailscale is a trademark of Tailscale Inc. This project is not affiliated with it.
