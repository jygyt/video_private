# Video Private · Android 私密库与全格式本地播放预览

这是 [设计文档](docs/superpowers/specs/2026-12-30-video-private-design.md) 中 **Phase 1A（普通本地播放）+ Phase 1B（单空间隐私基座）+ Phase 1C（仅复制加密入库、私密流式解密播放与解密导出）** 的实现进度。**当前阶段所有来源严格仅复制入库，已关闭删除原片；故障恢复与可选原片删除将在 Phase 1D 完成验收后开放，请勿将本阶段产物当作视频唯一备份。**

## 当前已实现能力

- **离线登录与原生密钥托管（Phase 1B）**：冷启动、系统锁屏（`ACTION_SCREEN_OFF` 零宽限）及后台超时锁定后均强制返回本地登录页；32B VMK 仅在原生 Kotlin 内存托管，双槽定长配置（Argon2id + AES-256-GCM）与 SQLCipher 4.22 加密库强制存储在内部 `noBackupFilesDir`，严禁 `/Android/data/` 外部存储与明文 `SharedPreferences`，并启用窗口 `FLAG_SECURE`、原生 `SurfaceView.setSecure(true)`、隐私遮罩及全量备份排除。
- **`.vpriv` v1 加密容器与仅复制入库（Phase 1C）**：
  - 单趟 O(1) 内存流式分块加密（64 KiB AES-256-GCM），由 `HKDF-SHA256(DEK, info)` 隔离派生 `key_meta` / `key_thumb` / `key_sub` / `key_video` 四子密钥，完整 96 字节文件头纳入元数据 AAD 认证，支持内嵌加密缩略图与加密外挂字幕包。
  - 导入写入独占 `<uuid>.vpriv.tmp`（随机 UUID 文件名，磁盘零原片名），落盘 `fsync` 后执行**全量回读与 SHA-256 校验**，原子重命名并提交 SQLCipher 事务后重开复核；严禁修改或删除原片。
- **双内核私密流式解密播放（Phase 1C）**：
  - **Media3 主内核**：通过自定义原生 `VprivAwareDataSourceFactory` 直接内存解密 `vpriv://` 与 `vpriv-sub://`，零 HTTP 开销、零明文临时文件，支持原生 `SurfaceView` 输出；检测到不支持的视频或无受支持音轨（如 DTS / TrueHD）时自动切换 `libmpv`。
  - **MPV 兜底内核**：通过仅绑定 `127.0.0.1:0` 的 `LocalMediaProxy` 配合常量时间 `X-Stream-Token` 请求头鉴权与 HTTP 206 Range 按需内存解密；退出播放页或锁定时立即关闭全部直读句柄并吊销代理流。
- **逐字节一致解密导出（Phase 1C）**：显式弹窗确认明文暴露范围后，由系统文档选择器指定目标直接流式解密写入（无中间明文缓存），写入后执行 SHA-256 与目标回读一致性校验；失败或锁定立即尝试清理不完整目标，且不删除库内密文。

## 开发与构建

本机使用 Flutter 3.50.4、Dart 3.14.4、JDK 17、Android SDK / Build Tools 36 和 NDK 28.2.13676358。主要原生依赖包括 Media3 1.9.2、`media_kit` 1.2.6、`sqlcipher-android` 4.22.0、`androidx.sqlite` 2.7.0 与 `argon2kt` 1.6.0。

```powershell
flutter analyze
flutter test
Push-Location android; .\gradlew.bat :app:testDebugUnitTest; Pop-Location
flutter build apk --debug --target-platform android-arm64
```

开发包输出路径：`build/app/outputs/flutter-apk/app-debug.apk`（仅 `arm64-v8a`，未配置发布签名）。

## 下一步（Phase 1D & Phase 2）

1. **Phase 1D（故障恢复与可选删除）**：补齐进程中断任务恢复、健康检查与无库重建索引（`R01–R03`）、源身份核对与分来源删除授权测试（`D01–D04`），通过后才按已验证来源开放“删除原片”。
2. **Phase 2（双空间与批量扫描）**：启用伪装双空间密码、浏览器下载目录专项扫描与批量队列、完整播控手势与 Media3 FFmpeg 音频扩展。
3. **真机实测**：在 Android 真机验证 `sqlcipher-android` / `argon2kt` JNI 运行、原生 HDR10 / Dolby Vision 输出、`VprivDataSource` / `LocalMediaProxy` 4K Seek 内存与防扫描隔离。
