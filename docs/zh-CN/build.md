<!-- SPDX-FileCopyrightText: 2026 ybblab -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# 从源码构建

[English](../en/build.md) · [返回 README](../../README.md)

所有命令均从仓库根目录运行。各 Go 模块的 `go.mod` 指定 Go 工具链版本。构建会将共用界面和资源从 `controller/web/`、`design/` 复制到相应应用。

| 目标 | 环境 | 构建命令 |
| --- | --- | --- |
| Android 被控端 | JDK 17、Android SDK 35、NDK 28.2.13676358、CMake 3.22.1、Go、Rust + Cargo、protoc | `scripts/build-tsnet.sh` 和 `scripts/build-easytier.sh android`，再运行 `host/android/gradlew -p host/android :app:assembleDebug` |
| Android 控制端 | JDK 17、Android SDK 35、NDK 28.2.13676358、Go、Rust + Cargo、protoc | `scripts/build-android-controller.sh debug` |
| macOS 控制端 | macOS、Xcode 工具、Go、Rust + Cargo、protoc | `scripts/build-easytier.sh desktop`，再运行 `scripts/build-macos.sh` |
| iOS 模拟器控制端 | macOS、Xcode、iOS Simulator SDK、Go | `scripts/build-ios.sh simulator` |
| iOS 真机控制端 | macOS、Xcode、iOS SDK、Go | [真机签名与安装](ios-install.md#用-mac-的-xcode-签名并安装) |
| Windows 控制端 | Go、.NET 10 SDK、Rust + Cargo、protoc | `scripts/build-easytier.sh desktop`，再运行 `scripts/build-windows.sh x64` |
| Linux 控制端 | Linux、Go、Rust + Cargo、protoc、C 编译器、pkg-config、GTK 3 和 WebKitGTK 4.1 开发包 | `scripts/build-linux.sh` |

macOS 和 Windows 控制端没有先构建 EasyTier 组件时仍可编译，但不包含 EasyTier。iOS 控制端不包含 EasyTier。

推送 `v*` 标签后，GitHub Actions 会构建并发布各平台安装包。GitHub 的 macOS 构建机经常不够用，发布时可能缺少 DMG。这时在 Actions 页面运行 “Add macOS DMG to a release”，即可把 DMG 补进已有的发布，其他安装包不变。

Android 构建使用 Gradle Wrapper。请配置 `ANDROID_HOME`，或在 Android 工程中使用本机的 `local.properties` 指向 SDK。安卓 APK 位于对应模块的 `app/build/outputs/apk/`，其他本地控制端产物位于 `build/`。

新版 Android 被控端和控制端 APK 提供 `arm64-v8a` 和 `x86_64`。仅支持 32 位应用的 Android 系统无法安装或升级到这些 APK。

```sh
(cd controller/core && go vet ./...)
```

GitHub Actions 根据公开版本标签运行 `scripts/dist.sh`，生成正式安装包。安装包和校验值从 [GitHub Releases](https://github.com/fengfansjtu/DD-Remote_EasyTier/releases) 下载。本仓库的 Release 不提供 iOS IPA，iOS 控制端请[从源码构建](ios-install.md)。

### 手动更新桌面控制端

macOS `0.2.0` 自签版需要手动更新。如果 macOS 或 Windows 控制端无法在应用内验证安装包的发布者，请从 [GitHub Releases](https://github.com/fengfansjtu/DD-Remote_EasyTier/releases) 下载对应系统的安装包，并用同一版本的 `SHA256SUMS` 核对文件。关闭 DD远程 后，macOS 用户可打开 DMG 并将应用拖入「应用程序」替换旧版，Windows 用户可运行下载的安装程序覆盖安装。
