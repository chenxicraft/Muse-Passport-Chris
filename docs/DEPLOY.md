# 构建与部署

如果有预签名更新包或只准备启动更新站，可以直接跳到 [一键部署](#一键部署到服务器)。

适用设备为搭载 ESP32-C3 和 240×320 竖屏的 FoloToy AI Passport。准备 Android SDK 36、JDK 17 或以上、Python 3.13、ESP-IDF v6.0.1、USB 数据线，以及带有效 HTTPS 证书的域名。下面的命令从仓库根目录运行。

## 生成你自己的签名密钥

```bash
python3.13 -m venv .venv
. .venv/bin/activate
python -m pip install cryptography
python tools/configure_release.py
python android/tools/setup_signing.py
```

以上命令生成或复用部署密钥。Android 的 APK 签名保存在 `android/.private/`。ESP32 镜像签名保存在 `esp32/.private/`。OTA 清单签名和生成的公钥输入保存在根目录 `.private/`。复制仓库或换电脑发布时要保留这三组原有密钥。修改更新网址可以在 App 内完成。换 APK 签名需要重新安装 App。换固件镜像公钥或 OTA 清单公钥时，需要用 USB 安装匹配的新固件。

## 构建 App 与固件

```bash
python android/tools/prepare_sensevoice.py
python android/tools/prepare_text_model.py
bash android/tools/build.sh -PpassportVersionName=1.0.24 -PpassportVersionCode=33 :app:assembleRelease
PASSPORT_PROJECT_VERSION=1.0.5-ota.22 bash esp32/tools/passport.sh release-build
```

Android APK 位于 `android/app/build/outputs/apk/release/app-release.apk`。默认应用 ID 为 `org.musepassport.companion`。自定义 ID 请在 Gradle 参数中设置 `-PpassportApplicationId=...`，并在生成清单时传入同一个 `--apk-package`。之后升级保持 ID 和签名一致。

固件 OTA 文件为 `esp32/build-muse-folotoy-passport-release/muse-gadget.bin`。首次从官方或其他签名的固件迁移时，接 USB，确认实际串口后在 `esp32/` 下运行以下命令。

```bash
idf.py -B build-muse-folotoy-passport-release -p "$PASSPORT_PORT" flash
```

令 `PASSPORT_PORT` 指向自己的 USB 串口。这个命令使用对应构建目录中的多段刷写配置。

## 生成签名更新

```bash
python server/stage_release.py \
  --image esp32/build-muse-folotoy-passport-release/muse-gadget.bin \
  --build 21 \
  --apk android/app/build/outputs/apk/release/app-release.apk \
  --apk-version 1.0.23 --apk-version-code 32 \
  --firmware-note '填写本次固件改动。' --app-note '填写本次 App 改动。' \
  --output server/staged \
  --archive passport-site.tar.gz
```

这里的 `--build` 必须和固件嵌入版本 `1.0.5-ota.` 后的数字一致。App 的版本名、构建号和包名要和实际 APK 一致。发布新文件时递增相应构建号。重复发布同一文件可以重试。签名清单绑定构建号、长度及 SHA-256，App 和设备各自验证。

## 一键部署到服务器

在安装了 Python 3 和 Docker Compose 的 Linux 服务器上，只需下载 [部署脚本](../server/deploy.py)。有公网域名时，将 DNS 指向这台服务器，并让 Caddy 使用公网 80 和 443 端口申请 HTTPS 证书。 [Caddy 自动 HTTPS](https://caddyserver.com/docs/automatic-https#hostname-requirements)

```bash
curl -fL https://raw.githubusercontent.com/chenxicraft/Muse-Passport-Chris/main/server/deploy.py -o deploy.py
python3 deploy.py --domain updates.example.org --archive passport-site.tar.gz
```

`--archive` 可选。已有兼容的签名包时，脚本会检查内容并发布。暂时没有签名包时，省略该参数即可启动空站。等拿到签名包后，在同一目录带上参数重跑。安装和构建私钥留在发布端。

若已有 HTTPS 反向代理，或想让对外端口由代理配置，请使用本机端口模式。

```bash
python3 deploy.py --http-port 18080 --archive passport-site.tar.gz
```

让反向代理转发到本机 `127.0.0.1:18080`。给手机 App 填的是代理对外提供的 HTTPS 地址。可以用 `--directory` 选择站点所在目录，默认是 `~/passport-updates`。

## 手工部署到已有静态站

在已有 HTTPS 服务器建一个专用公开目录，可以在同一台机器发布，或使用 SSH 发布。赋予发布账号写权限、静态站读权限，关闭目录索引和隐藏文件访问。

```bash
python server/publish.py server/staged --ssh-host my-server --root /srv/passport-updates
```

在同一台机器运行时省略 `--ssh-host`。发布脚本先核对文件长度、哈希、清单格式及版本，再发布按哈希命名的文件，最后切换最新清单。App 和设备仍会用各自配置的公钥验证签名。

## 验证发布

用你自己的对外 HTTPS 地址替换示例。检查两个 JSON 显示本次版本，并完整下载 JSON 中的文件，核对字节数及 SHA-256。为当前清单禁用中间缓存。按哈希命名的文件可以长期缓存。

```bash
public_base=https://updates.example.org:8443
curl -fsS "$public_base/health.txt"
curl -fsS "$public_base/latest.json"
curl -fsS "$public_base/android/latest.json"
```

把同一个 HTTPS 地址填入 App 右上角菜单里的「更新服务器」。空地址会关闭自动检查。离线语音模型和蓝牙连接可以独立使用。打开 App 后，有新版会在对应卡片提示，点按才展开详情。
