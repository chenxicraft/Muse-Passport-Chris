# Passport 更新站

更新站提供静态文件。一键部署或使用现有静态站的步骤见 [部署文档](../docs/DEPLOY.md)。

- `deploy.py` 在带 Docker Compose 的服务器上一键运行服务，可选导入已签名的更新包。
- `stage_release.py` 生成固件和 APK 的签名清单、更新日志和下载页。
- `publish.py` 可以更新本地目录，或用 SSH 更新 服务器目录。通过 `--root` 指定站点位置。
- `latest.bin`、`android/latest.bin` 是更新客户端读取的签名清单。JSON 为版本、大小、日志等显示数据。
- 下载件在 `images/` 与 `android/` 中按 SHA-256 命名，可以在发布新版本时保留旧下载。
