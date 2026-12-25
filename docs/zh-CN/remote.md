<!-- SPDX-FileCopyrightText: 2026 ybblab -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# DD远程的架构与使用边界

[English transport and remote-use guide](../en/remote.md) · [返回 README](../../README.md)

## 被控端与控制端

Android 被控端以 Android shell 身份运行引擎，在独立虚拟屏幕创建桌面和启动允许的应用。手机实体屏幕可以保持锁定。控制端接收画面及符合系统条件的音频，并把触控、按键等输入送回虚拟屏幕。

被控端需要 Android 13 或更高版本。控制端打出的文字经 DD远程 自带的键盘送到手机光标处：拼音等输入过程中的候选会实时显示在手机输入框里，确定后的中文、英文、表情和粘贴的长文本逐段写入，就像在手机上直接打字。远程会话开始时引擎自动切换到这个键盘，会话结束后换回机主原来的键盘；机主在手机实体屏幕上打字时，也会立即换回原来的键盘。

引擎支持无线调试、网络调试、Shizuku 和 Root 四种启动方式。无线调试适合一般未 Root 的手机。Root 方式仅用于启动时切换到 shell 身份。

被控端在 `host/android/`。各平台共用 `controller/web/` 的控制页面和 `controller/core/` 的 Go 核心，各平台窗口负责显示页面和处理系统交互。共用样式和标志来自 `design/`。

![Android 引擎、虚拟屏幕与控制端的关系示意](../../assets/images/how-it-works.zh.svg)

## 连接、配对与隐私

被控端启动远程后，可以让同一 Wi-Fi 上的控制端发现并连接。跨网时使用内置纯用户态 EasyTier（`no_tun` + `smoltcp` 数据平面，无需 Root、无需系统 VPN 授权）：在两端配置相同的网络名称（`networkName`）、网络密钥（`networkSecret`）及节点服务器（默认内置国内节点 `tcp://183.230.36.171:11010`、`tcp://et1.fuis.top:11010`、`tcp://easytier.weiai.org.cn:11010`、`wss://bja-etpbc.teleseon.cn`，也可填自建节点），或直接从被控端「添加设备 → EasyTier 跨网配对」生成 `ddremote://easytier?...` 二维码/邀请链接，控制端扫码或粘贴即可自动加入网络并完成 TLS 公钥校验配对。网络切换时控制端尝试恢复会话。

使用局域网时，两端连接同一 Wi‑Fi（或跨网段/虚拟局域网手动输入 IP），在控制端扫码或输入 6 位配对码。使用 EasyTier 时，已配对的设备优先走可达的局域网，必要时经 EasyTier 点对点直连或节点中继加密转发。

**局域网与 EasyTier 共享同一份配对信任**：控制端记录的是 Android 设备的 TLS 公钥指纹（安全校验码）与配对令牌，而不是某一条网络线路。完成一次配对后，局域网与 EasyTier 跨网均可复用同一份配对记录和访问密码；连接时自动按“同一局域网直连 → 跨网 WebRTC / EasyTier 点对点直连 → EasyTier 节点加密中转”择优切换。

配对需要核对设备的安全校验码并使用一次性配对码，已配对的控制端可以撤销。被控端要求远程通知可用，并可在首页停止会话。受 Android 系统保护的内容可能无法出现在远程画面，音频转发也受播放策略及虚拟屏幕的应用运行状态限制。漏洞报告请见 [SECURITY.md](../../SECURITY.md)。

![从局域网直连到经 EasyTier 跨网的连接路线示意](../../assets/images/network-paths.zh.svg)

## 本机验证

首次连接时输入被控端的访问密码。在支持的控制端上选择「开启本机验证」，下次连接时会自动请求 Face ID、触控 ID、Windows Hello 或 Android 系统身份验证。取消后可以重试，也可以点下方的「使用访问密码解锁」。在「设置 → 本机验证」中单独管理这次配对。从设置中开启时需要重新输入访问密码。

每次解锁时，控制端在本机对一次性随机值签名，被控端保存公钥。指纹和面容信息留在本机，控制端不保存访问密码。修改访问密码或撤销配对后，原有本机验证失效。Linux 等暂不支持本机验证的控制端直接使用访问密码。

## 界面示例

以下配图使用示例数据。

| 被控端首页 | 控制端虚拟桌面 |
| --- | --- |
| ![安卓被控端首页](../../assets/images/host-home.zh.png) | ![控制端虚拟桌面](../../assets/images/controller-home.zh.png) |

- [设备列表](../../assets/images/controller-devices.zh.png)和[链路与画质设置](../../assets/images/controller-settings.zh.png)
- [静默媒体播放](../../assets/images/quiet-media.zh.png)
- [安全配对](../../assets/images/security-pair.zh.png)、[访问解锁](../../assets/images/security-unlock.zh.png)和[安全提醒](../../assets/images/security-alerts.zh.png)

更多技术细节见[英文传输与使用指南](../en/remote.md)和[控制端架构](../../controller/README.md)。
