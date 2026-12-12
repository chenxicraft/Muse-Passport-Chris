# Muse-Passport-Chris 图文上手指南

适用 FoloToy AI Passport 和 64 位 Android 8.0 以上手机。截图来自模拟器中的公开版。 [下载图文 PDF](Muse-Passport-Guide.pdf)

## 1. 安装并连接设备

首次安装，请从 [Muse-Passport-Chris 首页](https://chenxicraft.github.io/Muse-Passport-Chris/) 分别刷入 Passport 固件、安装 Android App。已装好兼容的蓝牙桥接固件时，可以跳到 App 配对。

| 打开 App | 按引导配对 |
| --- | --- |
| <img src="images/home.png" width="240" alt="Muse Passport 首页，设备卡片上有连接设备按钮"> | <img src="images/pair.png" width="240" alt="准备连接 Passport 面板，底部有开始搜索按钮"> |
| 点「连接设备」。 | 打开 Passport，放在手机旁边。点「开始搜索」，允许附近设备权限，选择设备并按提示输入配对码。 |

### 生成 SDK Token 并绑定 Muse 账号

首次绑定 Muse 账号需要 SDK Token。已绑定且能正常收发消息的设备可以跳过。

1. 打开 [Muse 官方 SDK Token 生成页面](https://gadgets.muse.ai/settings/sdk-tokens)，用官方 Muse App 里的同一个账号登录。
2. 在 **Your tokens** 区域勾选同意 SDK 条款，点 **Generate token**，再点 **Copy** 复制以 `mgst_` 开头的完整 Token。手头已有同一账号的有效 Token，可以直接用。
3. 蓝牙配对后，打开 **Muse Passport** 首页的「设备 Token 设置」→「设置 SDK token」，粘贴并点「保存到设备」。Passport 会自动重启。
4. 打开**官方 Muse App**，进入「设置」→「设备」，开启「开发者模式」并点「添加设备」，选择自己的 `MuseGadget-…`。设备提示确认时，按一下中键。

Muse Passport 显示绿色连接状态后，按住中键说一句话，松手发送，确认 Passport 收到回复。

## 2. 说话、看回复和切换模型

<img src="images/firmware-home.png" width="168" alt="Passport 固件首页，显示 Muse 头像和名称"> <img src="images/firmware-reply.png" width="168" alt="Passport 回复页，Muse 头像位于回复气泡左侧">

| 按键 | 操作 |
| --- | --- |
| 中键，按住再松手 | 录音并发送。手机离线转写，发送给 Muse 的是文字。 |
| 上键 / 下键 | 回看较早内容 / 回到较新内容。回复页默认显示最新一屏。 |
| 中键，单击 / 双击 | 回复页回首页 / 首页进入设置。 |

点首页的「语音识别模型」可切换基础或高精度模式。高精度模型约 240 MB，公开版从[上游模型仓库](https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/tree/2365baeacb507f821a0c8120fcee3d484dba7a07)下载并校验。下载后可离线转写。

<img src="images/speech.png" width="240" alt="语音模型设置，显示基础和高精度离线识别">

## 3. 设置更新地址

公开版 App 已配置 [GitHub 更新服务](https://chenxicraft.github.io/Muse-Passport-Chris/)。使用自己部署的服务时，在右上角菜单打开「更新服务器」并填写 HTTPS 地址。有新版时，固件或 App 的对应卡片会显示「有新版本」。点按才展开更新日志和安装选项。

<img src="images/server.png" width="240" alt="更新服务器设置，地址输入框显示 HTTPS 地址示例">

写入固件时保持手机和设备靠近。Passport 需接电或电量至少 30%。固件完成校验后会自动重启。

## 4. 可选，自建更新服务

在装有 Python 3 和 Docker Compose 的服务器下载单文件 [deploy.py](../server/deploy.py)，把示例域名换成自己的域名，再执行：

```bash
python3 deploy.py --domain updates.example.org
```

公网 DNS 指向服务器，并开放 80 和 443 端口。已有 HTTPS 反向代理时，可以执行 `python3 deploy.py --http-port 18080`，再将代理转发到同一服务器的 `127.0.0.1:18080`。 [Caddy 自动 HTTPS](https://caddyserver.com/docs/automatic-https#overview)

已有匹配的签名更新包时，在命令末尾加 `--archive passport-site.tar.gz`。空站可以先部署，随后再导入更新包。把脚本输出的 HTTPS 地址填回 App。需要创建自己的更新包时，参见[构建与部署](DEPLOY.md)。

需要 Codex 协助时，可单独使用[无源码安装 Skill](../skills/muse-passport-quickstart/SKILL.md)。
