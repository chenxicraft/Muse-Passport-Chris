# Muse Passport Android

使用、构建和发布步骤见 [部署文档](../docs/DEPLOY.md) 和 [使用文档](../docs/USE.md)。

基础 Vosk 模型和 Sherpa-ONNX SDK 由构建工具从上游下载并验证。SenseVoiceSmall 权重由 App 下载并固定到 [上游提交](https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/tree/2365baeacb507f821a0c8120fcee3d484dba7a07)。模型来源、大小和 SHA-256 见 `SenseVoice.java`。
