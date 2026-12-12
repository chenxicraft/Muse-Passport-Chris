---
name: muse-passport-quickstart
description: Help install, pair, use, deploy a self-hosted update server, and troubleshoot already-built Muse Passport Android apps and FoloToy AI Passport firmware without checking out the project source.
---

# Muse Passport 快速上手

这份技能可以独立使用。先确认用户已有的 App、设备固件和目标。已有可用安装时直接从对应步骤开始。

## 安装与连接

- 使用用户已有的 Muse Passport APK、固件和发布说明，或其提供的可信发布页。若发布页还没有可下载的安装包，明确指出当前缺哪一个预编译文件。不要猜测发布地址，也不要把测试构建当成公开发行版。
- 从官方固件或不同签名的部署迁移时，使用该部署提供的完整 USB 安装包及刷写说明。OTA 单独的应用镜像和完整 USB 包用途不同。已有同签名的桥接固件时，优先使用 App 内更新。
- 打开 Muse Passport，点「连接设备」，按引导允许附近设备权限，选择 Passport，按提示完成蓝牙配对。有 Muse 连接错误时，可先在手机打开一次官方 Muse App，再回到伴侣 App 重试。
- 若确实需要 SDK token，请用户在 App 的「设备 Token 设置」自行输入自己的 token。排查时用界面状态和脱敏日志，不要求在聊天中粘贴 token。

## 日常使用和更新

- 按住 Passport 中键说话，松手发送。手机在本地转写，只把文字发送给 Muse。回复页默认显示最新内容，上键回看，下键返回较新的内容，中键回首页。
- 可在「语音识别模型」下载高精度模型。公开版从模型上游下载，无需配置 OTA 地址。安装的是早期版本时，以该版本的发行说明为准。
- 自托管更新时，在 App 的「更新服务器」填入部署者提供的 HTTPS 更新地址。有新版本会在对应卡片提示，点按查看日志或安装。App、固件和更新站必须使用匹配的签名。没有部署方地址时，可以先完成蓝牙和语音设置。
- 排查时区分蓝牙配对、Muse 账号连接和 OTA 更新三类状态。先确认是哪一步失败，再获取该处的完整报错。若问题需要重新构建源码或生成新签名包，说明所需产物，把已有安装能完成的步骤先做完。

## 可选的一键服务器部署

使用者可继续使用发布方提供的更新地址，也可选择自己部署。取得发布仓库里的独立 [deploy.py](https://github.com/chenxicraft/muse-passport/blob/main/server/deploy.py) 即可，无需下载 App 或固件源码。目标服务器需要 Python 3 和 Docker Compose。

- 用自己的域名自动启用 HTTPS。先确认 DNS 和公网 80、443 端口，再在服务器运行 `python3 deploy.py --domain updates.example.org`。
- 服务器已有 HTTPS 代理时，运行 `python3 deploy.py --http-port 18080`。将代理指向 `127.0.0.1:18080`，把代理的 HTTPS 地址填进 App。
- 有匹配的预签名站点包时，在命令后加 `--archive passport-site.tar.gz`。可以先创建空站，再用同一命令导入签名包。只有对应 App 和固件信任该签名，客户端才会接受更新。
- 对远程服务器执行命令前，确认用户指定的主机和部署方式。完成后打开 `/health.txt`，有签名包时再检查两个 `latest.json` 里的版本。首次安装的 APK 和完整 USB 固件由所选部署提供。
