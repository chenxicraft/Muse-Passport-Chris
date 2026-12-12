# Muse-Passport-Chris

把 FoloToy AI Passport 连到 Android 手机。按住设备中键说话，手机转写并发送给 Muse，回复在 Passport 上看。

## 从这里开始

| 先做什么 | 怎么做 |
| --- | --- |
| **1. 刷 Passport 固件** | 设备用 USB 接电脑，把[刷机请求](#flash)发给 Codex。已经装好这一版固件，可以跳到第 2 步。 |
| **2. 安装 App 并连接 Muse** | [下载 APK](https://github.com/chenxicraft/Muse-Passport-Chris/releases/latest/download/Muse-Passport.apk)，配对 Passport，再[设置 SDK Token](#sdk-token)并绑定 Muse 账号。 |
| **3. 有新版本时更新** | 打开 App，点对应卡片的「有新版本」。公开版已经配置更新服务。 |

<a id="flash"></a>

## 1. 一键刷入固件

用 USB 数据线把 **FoloToy AI Passport（ESP32-C3）** 接到电脑，然后复制这段话发给这台电脑上的 Codex。

```text
请帮我通过 USB 给 FoloToy AI Passport（ESP32-C3）刷入最新的 Muse Passport 公开版固件。
请按这份指南操作：https://raw.githubusercontent.com/chenxicraft/Muse-Passport-Chris/main/skills/muse-passport-quickstart/SKILL.md
直接使用 GitHub 发布的固件，无需克隆或下载源码。请先识别 USB 串口，等我确认设备后再刷入。
```

<details>
<summary>你还可以选择在终端手动刷机</summary>

在装有 Python 3.10 或以上的 macOS 或 Linux 电脑上运行命令，按提示输入实际串口。

```bash
curl -fsSLo passport-install.py https://raw.githubusercontent.com/chenxicraft/Muse-Passport-Chris/main/tools/install.py && python3 passport-install.py --firmware
```

[下载 USB 刷机包](https://github.com/chenxicraft/Muse-Passport-Chris/releases/latest/download/Passport-USB.zip)

</details>

## 2. 安装 Android App 并连接 Muse

[在 Android 手机上下载 APK](https://github.com/chenxicraft/Muse-Passport-Chris/releases/latest/download/Muse-Passport.apk)并安装。

<details>
<summary>你还可以选择用电脑一键安装 APK</summary>

Android 手机通过 USB 接到电脑，开启 USB 调试并允许这台电脑。

```bash
curl -fsSLo passport-install.py https://raw.githubusercontent.com/chenxicraft/Muse-Passport-Chris/main/tools/install.py && python3 passport-install.py --app
```

</details>

### 连接 Passport 蓝牙

1. 打开 Muse Passport，点「连接设备」。
2. 打开 Passport 并靠近手机。点「开始搜索」，允许附近设备权限，再选择自己的 Passport。
3. 在手机上输入 Passport 屏幕显示的六位蓝牙配对码。

<img src="docs/images/home.png" width="220" alt="Muse Passport 首页的连接设备按钮"> <img src="docs/images/pair.png" width="220" alt="连接引导底部的开始搜索按钮">

<a id="sdk-token"></a>

### 生成并保存 Muse SDK Token

首次绑定 Muse 账号需要 SDK Token。已绑定且能正常收发消息的设备可以跳过这一步。

1. 打开 [Muse 官方 SDK Token 生成页面](https://gadgets.muse.ai/settings/sdk-tokens)，用官方 Muse App 里的同一个账号登录。
2. 在 **Your tokens** 区域勾选同意 SDK 条款，点 **Generate token**，再点 **Copy** 复制以 `mgst_` 开头的完整 Token。手头已有同一账号的有效 Token，可以直接用。
3. 回到 **Muse Passport**，打开「设备 Token 设置」→「设置 SDK token」，粘贴后点「保存到设备」。Passport 会自动重启。
4. 在手机上打开**官方 Muse App**，进入「设置」→「设备」，开启「开发者模式」并点「添加设备」，选择自己的 `MuseGadget-…`。如果 Passport 提示确认，在设备上按一下中键。

Muse Passport 显示绿色连接状态后，可以按住 Passport 中键说一句话，松手发送，确认设备收到回复。

## 3. 更新 App 和 Passport

[GitHub 更新服务](https://chenxicraft.github.io/Muse-Passport-Chris/)已配置在公开版 App 中。有更新时，点固件或 App 卡片上的「有新版本」查看详情并安装。

更新固件时保持手机和 Passport 靠近，设备接电或剩余电量至少 30%。校验完成后，Passport 会自动重启。

<details>
<summary>用自己的服务器一键部署更新服务</summary>

在服务器安装 Python 3 和 Docker Compose。用自己的域名替换示例，然后复制命令。

```bash
curl -fsSLo deploy.py https://raw.githubusercontent.com/chenxicraft/Muse-Passport-Chris/main/server/deploy.py && python3 deploy.py --domain updates.example.org
```

可加上 `--archive passport-site.tar.gz` 导入匹配的签名包。 [获取签名包](https://github.com/chenxicraft/Muse-Passport-Chris/releases/latest/download/passport-site.tar.gz) · [部署细节](docs/DEPLOY.md#一键部署到服务器)

</details>

## 使用说明

<img src="docs/images/firmware-home.png" width="168" alt="Passport 固件首页，显示 Muse 头像和名称"> <img src="docs/images/firmware-reply.png" width="168" alt="Passport 回复页，Muse 头像位于回复气泡左侧">

| 按键 | 操作 |
| --- | --- |
| 按住中键，松手发送 | 手机离线转写录音，将文字发给 Muse。 |
| 上键和下键 | 在首页打开对话。进入对话后，上键看较早内容，下键看较新内容。 |
| 单击中键 | 从回复页回到首页。 |
| 首页双击中键 | 打开 Passport 设置。 |

想提高转写准确率，可在 Muse Passport 首页打开「语音识别模型」并下载高精度模型（约 240 MB）。下载完成后可离线使用。

如果蓝牙已连接但 Muse 未连接，先打开一次官方 Muse App，再回到 Muse Passport 重试。首次使用时，确认已保存同一账号的 SDK Token，并在官方 Muse App 里添加了设备。

[源码构建和部署](docs/DEPLOY.md) · [第三方许可证](THIRD_PARTY.md)
