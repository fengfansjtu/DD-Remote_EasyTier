<!-- SPDX-FileCopyrightText: 2026 ybblab -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

<div align="center">

<img src="design/logo-mark.svg" alt="DD远程（EasyTier 版）" width="84" />

# DD远程（EasyTier 版）

**基于 [`ybblab/DD-Remote`](https://github.com/ybblab/DD-Remote) 魔改，将底层跨网组网与中继彻底替换为内置纯用户态 [EasyTier v2.7.1](https://github.com/EasyTier/EasyTier)**<br />
无需 Tailscale 账号 · 无需 Root · 不占系统 VPN · 与原版 APK 并存安装

[下载 Release](https://github.com/fengfansjtu/DD-Remote_EasyTier/releases) · [上游原版 (ybblab/DD-Remote)](https://github.com/ybblab/DD-Remote)

[![License](https://img.shields.io/badge/license-Apache--2.0-2563EB?style=flat-square)](LICENSE)
![Mesh](https://img.shields.io/badge/mesh-EasyTier_v2.7.1-0EA5E9?style=flat-square)
![Host](https://img.shields.io/badge/host-Android_13%2B-22A06B?style=flat-square)
![Controller](https://img.shields.io/badge/controller-macOS_%C2%B7_Windows_%C2%B7_Linux_%C2%B7_Android_%C2%B7_iOS-16181D?style=flat-square)

**简体中文** · [English](docs/readme/README.en.md)

<br />

<img src="assets/images/host-home.zh.png" width="250" alt="Android 被控端" />&nbsp;&nbsp;&nbsp;&nbsp;<img src="assets/images/controller-home.zh.png" width="250" alt="控制端里的虚拟桌面" />

</div>

## 与原版 DD-Remote 的核心区别

本项目保留了原版优秀的虚拟屏幕、硬编解码、免 Root 注入与五端统一 UI，仅将跨网发现、打洞与中继传输层全面迁移至 **EasyTier**，并针对国内网络环境与共存安装做了专门适配：

| 对比项 | 上游原版（`ybblab/DD-Remote`） | 本项目（`DD-Remote_EasyTier`） |
| --- | --- | --- |
| **组网底层** | 内置 Tailscale（`tsnet` / Tailcat） | 内置 **EasyTier v2.7.1** 纯用户态组网进程（`easytier-helper`，`no_tun = true` + `smoltcp`） |
| **账号与控制面** | 需登录 Tailscale / Tailcat 账号 | **零第三方账号**：只需被控端与控制端填写相同的 `Network Name` 和 `Network Secret` 即可自动组网 |
| **默认中继/协调节点** | 依赖 Tailscale DERP / 上游网络环境 | 内置 **4 个实测可用中国大陆 EasyTier 公共节点**，支持自建私有节点与无缝迁移 |
| **Android 安装共存** | `com.ybblab.ddremote` / `com.ybblab.ddremote.controller` | 独立包名 `com.ybblab.ddremote.easytier` / `com.ybblab.ddremote.controller.easytier`，**可与原版并存不覆盖** |
| **跨平台发布构建** | 上游手工审批工作流 | GitHub Actions 自动构建 **Android / Linux (`x86_64` & `aarch64`) / Windows (`x64`) / macOS (Universal)** |

## EasyTier 组网配置

1. **填写网络凭据**：在**被控端（Host）**与**控制端（Controller）**的 EasyTier 设置中，配置完全一致的：
   - **网络名称（`Network Name`）**
   - **网络密钥（`Network Secret`）**（建议使用自定义高强度密钥，避免与其他人串网）
2. **默认内置中国大陆公共节点**（开箱即用，也可替换为自建 `easytier-core` 节点）：
   - `tcp://183.230.36.171:11010`
   - `tcp://et1.fuis.top:11010`
   - `tcp://easytier.weiai.org.cn:11010`
   - `wss://bja-etpbc.teleseon.cn`
3. **连接与配对**：两端接入同一 EasyTier Mesh 网络后，即可按原版流程核对安全校验码、输入一次性配对码与访问密码建立远程桌面连接。

## 特性

- **锁屏远程**：应用运行在独立虚拟屏幕，实体屏幕不亮、不外放
- **免 Root**：无线调试、网络调试、Shizuku、Root 任选其一
- **只开允许的应用**：未勾选的应用不传画面，也不接受点击
- **就近直连**：同一 Wi‑Fi 局域网直连，跨网 WebRTC 点对点，EasyTier P2P / 节点中转兜底
- **零账号 · 不占 VPN**：纯用户态 EasyTier（`no_tun` + `smoltcp`），无需另装客户端、不占系统 VPN 通道
- **五端一致**：macOS、Windows、Linux、Android、iOS 共用一套界面

## 工作原理

<p align="center"><img src="assets/images/how-it-works.zh.svg" width="880" alt="控制端与 Android 端之间的操作路线和画面路线" /></p>

<p align="center"><img src="assets/images/network-paths.zh.svg" width="880" alt="同一 Wi‑Fi 直连、远程点对点直连、加密中转保底三条线路" /></p>

被控端以 Android shell 身份运行引擎，创建虚拟屏幕、硬件编码画面并注入输入。跨网阶段由内置的 `easytier-helper`（Rust `easytier v2.7.1`，纯用户态 `smoltcp` 协议栈，不创建 TUN 虚拟网卡，不抢占系统 VPN）完成设备发现、打洞与端口转发，画面与控制指令在设备之间端到端加密传输。详见[架构说明](docs/zh-CN/remote.md)。

## 安全

- 配对需核对安全校验码、输入一次性配对码，并通过访问密码
- 密码连续输错 5 次，自动移除该控制端
- EasyTier 网络名、网络密钥及连接令牌仅通过受限 stdin JSON 通道传递给子进程，不出现在命令行参数中
- 远程期间手机常驻通知，一键断开；关掉通知即停止远程
- 连接与敏感权限记录加密保存在手机本机，不可删改

漏洞请参考 [SECURITY.md](SECURITY.md)。

## 开始使用

1. 从本仓库 [Releases](https://github.com/fengfansjtu/DD-Remote_EasyTier/releases) 下载对应安装包：
   - **Android 被控端（Host）**：`DD-Remote-Host-*-android.apk`（Android 13+，64 位 `arm64-v8a` / `x86_64`，包名 `com.ybblab.ddremote.easytier`）
   - **Android 控制端（Controller）**：`DD-Remote-Controller-*-android.apk`（Android 8.0+，包名 `com.ybblab.ddremote.controller.easytier`）
   - **桌面端控制端**：按需选择 Windows（`.exe`）、macOS（`.dmg`）或 Linux（`.tar.gz`）
2. 被控端完成无线调试 / Shizuku 授权后，在两端配置相同的 EasyTier `Network Name` 和 `Network Secret` 并开始配对（iOS 自签见[说明](docs/zh-CN/ios-install.md)）。

## 源码构建

```sh
scripts/build-easytier.sh                                 # 编译内置 EasyTier（桌面 + Android ABI）
host/android/gradlew -p host/android :app:assembleDebug   # Android 被控端
scripts/build-android-controller.sh debug                 # Android 控制端
scripts/build-linux.sh                                    # Linux 控制端
scripts/build-macos.sh                                    # macOS 控制端
```

其他平台与测试见[源码构建](docs/zh-CN/build.md)。

```text
easytier-helper/    纯用户态 EasyTier v2.7.1 组网进程（Host + Controller 共用）
host/android/       Android 被控端：应用、引擎、虚拟桌面、内置 EasyTier
controller/web/     所有控制端共用的控制页面
controller/core/    共用 Go 核心（内置 EasyTier 子进程管理与测试）
controller/*/       各平台窗口外壳（Android / iOS / Linux / macOS / Windows）
design/             标志与共用样式
```

## 致谢与许可证

- 上游原项目：[ybblab/DD-Remote](https://github.com/ybblab/DD-Remote)
- 组网核心：[EasyTier/EasyTier](https://github.com/EasyTier/EasyTier)
- 更新日志：[简体中文 CHANGELOG](docs/zh-CN/CHANGELOG.md) · [English CHANGELOG](docs/en/CHANGELOG.md)
- 开源协议：[Apache-2.0](LICENSE) · [第三方声明](NOTICE)
