# Muse Passport

FoloToy AI Passport 的社区伴侣。按住设备中键录音，Android 在手机上将语音转成文字，再通过你的 Muse 账号发送。设备可查看回复并用上下键回看。更新站可部署在支持 HTTPS 的服务器或静态站。

| 目录 | 内容 |
| --- | --- |
| [android](android/) | Android 伴侣、蓝牙桥接、离线转写和自更新 |
| [esp32](esp32/) | FoloToy AI Passport 固件、按键、显示和 BLE OTA |
| [server](server/) | OTA 签名清单、静态更新站、服务器部署脚本和容器配置 |
| [skills/muse-passport](skills/muse-passport/) | Codex 构建、部署及验收技能 |

- [构建与部署](docs/DEPLOY.md)
- [图文使用说明](docs/USE.md) · [PDF](docs/Muse-Passport-Guide.pdf)
- [一键部署到服务器](docs/DEPLOY.md#一键部署到服务器)
- [无需源码的独立 Skill](skills/muse-passport-quickstart/SKILL.md)
- [第三方来源与许可证](THIRD_PARTY.md)

此仓库提供源码、图文说明和部署工具。可安装的 App 和固件由具体发布方构建并签名。

## 一键安装 Codex 技能

从仓库根目录运行以下命令。

```bash
bash tools/install-skill.sh
```

重新打开 Codex 会话，在这个仓库里输入以下请求。

```text
$muse-passport 帮我构建 Android 和 Passport 固件，并为我的服务器 准备自托管更新
```

源代码使用 Apache-2.0。第三方组件的许可见 [NOTICE](NOTICE) 和 [第三方来源与许可证](THIRD_PARTY.md)。

- [GitHub 发布准备](docs/GITHUB.md)
