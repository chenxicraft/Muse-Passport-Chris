# GitHub 发布准备

从这份源码快照开始建立新历史。在发布前确认仓库名、公开署名与相关素材的授权。公有仓库中的 Git 作者名称和邮箱也会公开，可在 GitHub 账号的邮箱设置中选择 noreply 地址。

```bash
git init -b main
git status --short --ignored
git add .
git diff --cached --stat
git diff --cached --check
```

核对暂存区只包含源码、许可、文档和原始公开素材。生成的私钥、更新站输出、模型权重、账号会话与构建缓存留在本地。审阅完成后再提交，并推送到你选定的 GitHub 仓库。

若 GitHub Releases 还要提供可安装 APK 或可刷写镜像，请从独立部署密钥构建。一次发布的两端应使用同一 OTA 清单信任，USB 与 BLE OTA 使用各自正确的文件。部署和发布步骤见 [构建与部署](DEPLOY.md)。
