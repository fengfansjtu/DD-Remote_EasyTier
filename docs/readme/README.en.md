<!-- SPDX-FileCopyrightText: 2026 ybblab -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

<div align="center">

<img src="../../design/logo-mark.svg" alt="DD-Remote (EasyTier Edition)" width="84" />

# DD-Remote (EasyTier Edition)

**A fork of [`ybblab/DD-Remote`](https://github.com/ybblab/DD-Remote) with the networking layer completely replaced by embedded userspace [EasyTier v2.7.2](https://github.com/EasyTier/EasyTier).**<br />
No Tailscale account · No root required · Leaves your VPN slot free · Installs side-by-side with official DD-Remote

[Download Releases](https://github.com/fengfansjtu/DD-Remote_EasyTier/releases) · [Upstream (ybblab/DD-Remote)](https://github.com/ybblab/DD-Remote)

[![License](https://img.shields.io/badge/license-Apache--2.0-2563EB?style=flat-square)](../../LICENSE)
![Mesh](https://img.shields.io/badge/mesh-EasyTier_v2.7.2-0EA5E9?style=flat-square)
![Host](https://img.shields.io/badge/host-Android_13%2B-22A06B?style=flat-square)
![Controller](https://img.shields.io/badge/controller-macOS_%C2%B7_Windows_%C2%B7_Linux_%C2%B7_Android_%C2%B7_iOS-16181D?style=flat-square)

[简体中文](../../README.md) · **English**

<br />

<img src="../../assets/images/host-home.zh.png" width="250" alt="Android Host" />&nbsp;&nbsp;&nbsp;&nbsp;<img src="../../assets/images/controller-home.zh.png" width="250" alt="Virtual desktop in the Controller" />

</div>

## Key Differences from Upstream DD-Remote

This repository preserves the virtual display engine, hardware encoding, rootless input injection, and cross-platform UI from `ybblab/DD-Remote`, while replacing the entire Tailscale / Tailcat mesh layer with **EasyTier** and adapting defaults for Mainland China networks and side-by-side installation:

| Aspect | Upstream (`ybblab/DD-Remote`) | This Fork (`DD-Remote_EasyTier`) |
| --- | --- | --- |
| **Mesh Layer** | Embedded Tailscale (`tsnet` / Tailcat) | Embedded **EasyTier v2.7.2** userspace helper (`easytier-helper`, `no_tun = true` + `smoltcp`) |
| **Account & Control Plane** | Requires Tailscale / Tailcat login | **Zero third-party accounts**: connect Host and Controller by sharing the same `Network Name` and `Network Secret` |
| **Default Public Nodes** | Tailscale DERP / upstream defaults | Ships with **4 verified Mainland China EasyTier public nodes**, and supports custom / self-hosted nodes |
| **Side-by-Side Android IDs** | `com.ybblab.ddremote` / `com.ybblab.ddremote.controller` | Isolated IDs `com.ybblab.ddremote.easytier` / `com.ybblab.ddremote.controller.easytier` — **coexists without overwriting official APKs** |
| **Release Automation** | Upstream manual release workflow | Automated GitHub Actions builds for **Android / Linux (`x86_64` & `aarch64`) / Windows (`x64`) / macOS (Universal)** |

## EasyTier Mesh Setup

1. **Configure matching network credentials**: On both **Host** and **Controller**, set the exact same:
   - **Network Name**
   - **Network Secret** (the Host generates a random one on first use, and scanning or pasting its invitation copies it to the Controller; you can also set your own strong secret)
2. **Built-in default Mainland China public nodes** (ready out of the box, or replace with your self-hosted `easytier-core` peers):
   - `tcp://183.230.36.171:11010`
   - `tcp://et1.fuis.top:11010`
   - `tcp://easytier.weiai.org.cn:11010`
   - `wss://bja-etpbc.teleseon.cn`
3. **Pair and connect**: Once both devices join the same EasyTier mesh, pair using the security verification code, one-time pairing code, and access password as usual.

## Features

- **Remote access with the phone locked.** Apps run on an isolated virtual display while the physical screen stays dark and media audio stays off the phone’s speakers.
- **No root required.** Choose wireless debugging, network debugging, Shizuku, or root.
- **Only the apps you allow.** Apps you leave unselected are neither streamed nor available for remote input.
- **Direct connections when available.** Connect over the same Wi-Fi network, peer-to-peer over the internet with WebRTC, or via EasyTier P2P / node relay fallback.
- **No account & leaves your VPN slot free.** Embedded userspace EasyTier (`no_tun` + `smoltcp`) requires no separate VPN app and keeps Android's VPN slot available.
- **One interface across five platforms.** The Controller shares the same web UI across macOS, Windows, Linux, Android, and iOS.

## How it works

<p align="center"><img src="../../assets/images/how-it-works.zh.svg" width="880" alt="Input and video paths between the Controller and Android Host" /></p>

<p align="center"><img src="../../assets/images/network-paths.zh.svg" width="880" alt="Three network paths, from same-Wi-Fi and peer-to-peer connections to an encrypted relay" /></p>

The Host runs the engine as Android’s shell user to create a virtual display, encode video in hardware, and inject input. For remote discovery and traversal, `easytier-helper` (Rust `easytier v2.7.2` using a userspace `smoltcp` stack without creating a TUN interface) bridges control and media traffic between peers with end-to-end encryption. See the [architecture guide](../en/remote.md).

## Security

- Pairing requires checking the security verification code, entering a one-time pairing code, and verifying the access password.
- Five consecutive incorrect passwords automatically remove the Controller.
- EasyTier credentials (`networkName`, `networkSecret`, and bridge secrets) are passed exclusively over a stdin JSON channel and never via command-line arguments.
- A persistent notification on the phone lets you disconnect with one tap; dismissing it stops remote access.
- Connection and sensitive permission logs are encrypted on the phone and cannot be edited or deleted.

See [SECURITY.md](../../SECURITY.md) for vulnerability reporting.

## Download and install

| Device | Package | Installation |
|---|---|---|
| Host phone · Android 13+ | Host Android APK | Grant access and choose the apps you want to use remotely |
| Android 8+ controller | Controller Android APK | Install the controller APK |
| iPhone or iPad · iOS or iPadOS 16+ | Controller iOS IPA | [Sign, install and renew](../en/ios-install.md) |
| Windows x64 | Controller EXE | Run the per-user installer |
| Mac | Controller Universal DMG | Drag the app to Applications |
| Linux | Controller x86_64 or aarch64 archive | Extract and run `./install.sh` |

Self-signed Windows and macOS packages may trigger system warnings. The Mac app is not notarized by Apple. Update both apps using packages signed by the same signer as your previous installation. See the [changelog](../en/CHANGELOG.md).

## Getting started

1. Download release packages from [Releases](https://github.com/fengfansjtu/DD-Remote_EasyTier/releases) (`com.ybblab.ddremote.easytier` for Android Host, `com.ybblab.ddremote.controller.easytier` for Android Controller, plus Windows/macOS/Linux desktop packages).
2. Grant wireless debugging / Shizuku permissions on the Host, set matching EasyTier `Network Name` & `Network Secret` on both sides, and pair. On iOS, [self-signing is required](../en/ios-install.md).
3. After the first password unlock, enable Device authentication to use Face ID, Touch ID, Windows Hello or Android system authentication automatically. Choose **Use access password** to switch back. Linux uses the access password.
4. Manage each pairing in **Settings → Device authentication**. Biometric data stays on the controller. Changing the password or revoking the pairing invalidates the authorization.

## Building from source

```sh
scripts/build-easytier.sh                                 # Build embedded EasyTier (desktop + Android ABIs)
host/android/gradlew -p host/android :app:assembleDebug   # Android Host
scripts/build-android-controller.sh debug                 # Android Controller
scripts/build-linux.sh                                    # Linux Controller
scripts/build-macos.sh                                    # macOS Controller
```

See the [build guide](../en/build.md) for other platforms and tests.

| Directory | Contents |
| --- | --- |
| `easytier-helper/` | Userspace EasyTier v2.7.2 mesh helper (shared by Host & Controller) |
| `host/android/` | Host app, engine, virtual desktop, and EasyTier integration |
| `controller/web/` | Control page shared by all Controllers |
| `controller/core/` | Shared Go core (`easytier-helper` process orchestration & tests) |
| `controller/*/` | Platform-specific window shells (Android / iOS / Linux / macOS / Windows) |
| `design/` | Brand assets and shared styles |

## Acknowledgements & License

- Upstream project: [ybblab/DD-Remote](https://github.com/ybblab/DD-Remote)
- Mesh networking: [EasyTier/EasyTier](https://github.com/EasyTier/EasyTier)
- Changelog: [English](../en/CHANGELOG.md) · [简体中文](../zh-CN/CHANGELOG.md)
- License: [Apache-2.0](../../LICENSE) · [Third-party notices](../../NOTICE)
