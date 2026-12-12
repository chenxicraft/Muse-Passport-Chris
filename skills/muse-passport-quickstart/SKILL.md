---
name: muse-passport-quickstart
description: Install the public Muse Passport App or flash compatible FoloToy AI Passport firmware from published files, then assist with connection and updates without a source checkout.
---

# Muse-Passport-Chris 快速安装

主页 [Muse-Passport-Chris](https://chenxicraft.github.io/Muse-Passport-Chris/) 列出三个独立入口。只做用户需要的步骤。安装文件来自该页面和 [官方项目下载页](https://github.com/chenxicraft/Muse-Passport-Chris/releases/latest)。不要使用没有与设备和 App 签名配套的任意文件。

## 刷 Passport 固件

确认硬件是 FoloToy AI Passport（ESP32-C3）。列出 USB 串口，请用户通过插拔设备认领端口。若目标不明确，等用户确认。对已确认的设备执行：

```bash
curl -fsSLo passport-install.py https://raw.githubusercontent.com/chenxicraft/Muse-Passport-Chris/main/tools/install.py && python3 passport-install.py --firmware --port "$PASSPORT_PORT"
```

`PASSPORT_PORT` 是已确认的真实端口。安装器验证文件后只刷写四个必需区段。需要先拿到文件时，用 `--firmware --download-only`。只升级已经安装公开版固件的设备时，可使用 App 内更新。

## 安装并连接 Android App

在手机直接下载 [APK](https://github.com/chenxicraft/Muse-Passport-Chris/releases/latest/download/Muse-Passport.apk)，或在电脑有已授权 USB 调试的 Android 手机时执行：

```bash
curl -fsSLo passport-install.py https://raw.githubusercontent.com/chenxicraft/Muse-Passport-Chris/main/tools/install.py && python3 passport-install.py --app
```

多台设备时用 `--serial` 指定用户确认的目标。用 `--app --download-only` 只获取 APK。安装后打开 App 点「连接设备」完成蓝牙配对。首次绑定 Muse 时，请用户到 [Muse 官方 SDK Token 页面](https://gadgets.muse.ai/settings/sdk-tokens) 用 Muse App 的同一账号生成 Token，在 Muse Passport 首页的「设备 Token 设置」自行保存，再在官方 Muse App 的「设置」→「设备」开启开发者模式并添加设备。请用户直接在 App 输入 Token。

## 更新和恢复

公开版 App 默认使用 GitHub 更新服务。点卡片的「有新版本」查看并安装。使用自己的更新服务器时，参见 [部署说明](https://github.com/chenxicraft/Muse-Passport-Chris/blob/main/docs/DEPLOY.md)。验证安装情况只收集所需的脱敏日志。
