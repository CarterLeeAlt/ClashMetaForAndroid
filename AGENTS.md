# AGENTS.md

## 工作区清理

用户要求清理本项目时，默认按“只保留纯净 Git 源码与本地签名凭据”执行：先确保改动已提交，再用 `git status --ignored -s` 核对，将未追踪的生成物、构建缓存、临时目录与本地工具链移入回收站（遵循全局删除规范，不得改动任何 Git 追踪文件）：

- 临时目录与杂项：`.tmp\`、`*.log`、`*.hprof`
- 构建与打包产物：`.gradle\`、`build\`、`app\foss\release\`、`app\premium\release\`、`captures\`、`cmake-build-*\`、`.cxx\`、`app\src\main\assets\`
- 工作区工具链与缓存：工作区内按需放置的本地 JDK / Android SDK / Go / Gradle 缓存目录（如 `.toolchains\`、`.cache\` 等）

### 必须保留（绝不纳入清理）

- 本地签名密钥与凭据：`.signing\`、`signing.properties`、`*.p12`、`*.keystore`、`*.jks`
- 本机环境与服务配置：`local.properties`、`tracker.properties`、`google-services.json`

清理后核对 `git status --ignored -s` 仅保留上述受保护项（若存在），不得触碰仓库外路径（除非用户另有明确要求）。
