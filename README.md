# Video Private · Android 私密视频库与全格式本地播放器

这是 [设计文档](docs/superpowers/specs/2026-12-30-video-private-design.md) 中 **Phase 1A（普通双内核播放）+ Phase 1B（单空间离线隐私基座）+ Phase 1C（`.vpriv` v1 仅复制入库、私密流播放与解密导出）+ Phase 1D（故障恢复、健康检查/无库重建索引与全量复核安全删原片）** 的实现进度。

## 当前已实现能力

- **离线登录、原生密钥托管与防扫描隔离（Phase 1B）**：冷启动、系统锁屏（`ACTION_SCREEN_OFF` 零宽限）及后台超时后强制回登录页；32B VMK 仅由原生 Kotlin 内存托管，双槽定长配置与 SQLCipher 4.22 加密库强制存储在内部私有沙盒 `noBackupFilesDir`（严禁 `/Android/data/` 外部目录与明文 `SharedPreferences`）；配置 `allowBackup="false"`、`fullBackupContent` 与 `dataExtractionRules` 排除全部云备份与设备迁移，窗口启用 `FLAG_SECURE` 且原生 Media3 `SurfaceView` 挂载前调用 `setSecure(true)`。
- **`.vpriv` v1 加密容器与双内核私密流式解密播放（Phase 1C）**：64 KiB 分块 AES-256-GCM、`HKDF-SHA256` 四子密钥域隔离、完整 96 字节文件头 AAD 认证、加密缩略图与加密外挂字幕包；Media3 原生 `VprivAwareDataSourceFactory` 直读 `vpriv://`（无受支持音轨自动切换 `libmpv`），MPV 走 `127.0.0.1:0` 令牌鉴权 Range 代理；退出播放页或锁定立即断流吊销令牌。
- **故障恢复、健康检查与无库重建索引（Phase 1D `R01–R03`）**：支持在设置页执行「空间健康检查与索引重建」，自动清理中断任务残片、补齐重命名后未提交的 `.vpriv` 索引、对缺失/损坏文件做异常标记并保留原损坏密文不自动删除；重建条目绝不继承删原片授权。
- **全量复核永久删原片（Phase 1D `D01–D04`）**：导入默认仅复制保留原片；用户按条目触发「安全删除原片」并二次确认后，先后全量回读核验库内密文与原文件 SHA-256（拦截同长度内容替换与损坏密文），先落盘 `DELETE_UNKNOWN` 请求再通过 Android 永久删除接口执行一次（MediaStore API 30+ `createDeleteRequest` / API 29 `RecoverableSecurityException` / SAF `DocumentsContract.deleteDocument`，静态审计严禁 `createTrashRequest` 防进系统回收站），独立核查并展示原片删除与系统媒体索引状态；崩溃未决请求仅做查询核对、绝不自动重删。

## 开发与构建

本机使用 Flutter 3.50.4、Dart 3.14.4、JDK 17、Android SDK / Build Tools 36 和 NDK 28.2.13676358。主要原生依赖包括 Media3 1.9.2、`media_kit` 1.2.6、`sqlcipher-android` 4.22.0、`androidx.sqlite` 2.7.0 与 `argon2kt` 1.6.0。

```powershell
flutter analyze
flutter test
Push-Location android; .\gradlew.bat :app:testDebugUnitTest; Pop-Location
flutter build apk --debug --target-platform android-arm64
```

开发包输出路径：`build/app/outputs/flutter-apk/app-debug.apk`（仅 `arm64-v8a`，未配置发布签名）。

## 下一步（Phase 2 & Phase 3）

1. **Phase 2（伪装双空间与批量扫描）**：开放双空间伪装密码与独立 SQLCipher 分库、全盘/浏览器下载目录专项扫描与批量拉入队列、完整播控手势与 Media3 FFmpeg 音频扩展。
2. **Phase 3（NAS 高清片源）**：接入 WebDAV / HTTP(S) 直链与 SMB v2/v3 只读流式播放及 16–32 MiB 环形预读缓冲。
3. **真机专项实测**：在 Android 真机按设计文档 §6.2 逐项实测 `A01–A03`、`I01–I04`、`R01–R03`、`D01–D04`、`P01–P03` 与 HDR10/Dolby Vision 输出。
