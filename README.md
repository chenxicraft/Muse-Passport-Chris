# Muse Passport

把 FoloToy AI Passport 连到 Android 手机。按住设备中键说话，手机转写并发送给 Muse，回复在 Passport 上看。

## 从这里开始

| 先做什么 | 怎么做 |
| --- | --- |
| **1. 刷 Passport 固件** | 设备用 USB 接电脑，运行[刷机命令](#flash)。已经装好这一版固件，可以跳到第 2 步。 |
| **2. 安装 App 并配对** | [下载 APK](https://github.com/chenxicraft/muse-passport/releases/latest/download/Muse-Passport.apk)，打开 App 点「连接设备」。 |
| **3. 有新版本时更新** | 打开 App，点对应卡片的「有新版本」。公开版已经配置更新服务。 |

<a id="flash"></a>

## 1. 一键刷入固件

用 USB 数据线把 **FoloToy AI Passport（ESP32-C3）** 接到电脑。在装有 Python 3.10 或以上的 macOS 或 Linux 电脑上运行下面的命令，按提示输入实际串口。

```bash
curl -fsSLo passport-install.py https://raw.githubusercontent.com/chenxicraft/muse-passport/main/tools/install.py && python3 passport-install.py --firmware
```

只想下载文件也可以取 [USB 刷机包](https://github.com/chenxicraft/muse-passport/releases/latest/download/Passport-USB.zip)。

## 2. 安装 Android App 并配对

用手机 [下载 APK](https://github.com/chenxicraft/muse-passport/releases/latest/download/Muse-Passport.apk) 并安装。打开 App，点「连接设备」，按引导选中 Passport 并输入配对码。

<details>
<summary>用电脑一键安装 APK</summary>

Android 手机通过 USB 接到电脑，开启 USB 调试并允许这台电脑。

```bash
curl -fsSLo passport-install.py https://raw.githubusercontent.com/chenxicraft/muse-passport/main/tools/install.py && python3 passport-install.py --app
```

</details>

## 3. 更新 App 和 Passport

[GitHub 更新服务](https://chenxicraft.github.io/muse-passport/)已配置在公开版 App 中。有更新时，点固件或 App 卡片上的「有新版本」查看详情并安装。

<details>
<summary>用自己的服务器一键部署更新服务</summary>

在服务器安装 Python 3 和 Docker Compose。用自己的域名替换示例，然后复制命令。

```bash
curl -fsSLo deploy.py https://raw.githubusercontent.com/chenxicraft/muse-passport/main/server/deploy.py && python3 deploy.py --domain updates.example.org
```

可加上 `--archive passport-site.tar.gz` 导入匹配的签名包。 [获取签名包](https://github.com/chenxicraft/muse-passport/releases/latest/download/passport-site.tar.gz) · [部署细节](docs/DEPLOY.md#一键部署到服务器)

</details>

[图文使用说明](docs/USE.md) · [PDF](docs/Muse-Passport-Guide.pdf) · [源码构建和部署](docs/DEPLOY.md) · [第三方许可证](THIRD_PARTY.md)
