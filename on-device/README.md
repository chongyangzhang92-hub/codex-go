# On-device inference

The Kotlin sources under `src/main/kotlin/com/google/ai/edge/litertlm` come from
[Google LiteRT-LM v0.21.0](https://github.com/google-ai-edge/LiteRT-LM/tree/a38b9962f8f24a65b23d2d870770e43d7da2c8f6/kotlin/java/com/google/ai/edge/litertlm),
excluding tests and examples, Apache-2.0 (see LICENSE). Build with the same JDK 17 as the app.
Gradle resolves and verifies the matching native libraries from Google Maven. No prebuilt app,
additional JDK, service key or model weights are required to build this module.

Model weights are optional. The app verifies a pinned SHA-256 for downloads and Android file
imports, stores the weights in private no-backup storage and opens them only in a private process.
See the [E4B](https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm) and
[E2B](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm) model cards.
Local text inference does not need a network connection. Tools which access the web or external
services still require connectivity and the normal permissions.
