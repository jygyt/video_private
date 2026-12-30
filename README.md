# Video Private · Android 单空间隐私与本地播放预览

这是 [设计文档](docs/superpowers/specs/2026-12-30-video-private-design.md) 中 **Phase 1A（普通本地播放）+ Phase 1B（单空间隐私基座）** 的实现进度。**当前版本已完成离线登录、双槽原子密钥配置、SQLCipher 加密空间存储与自动锁定保护，但尚未开放 `.vpriv` 加密入库、原片删除、伪装双空间或 NAS 播放，请勿将其作为视频唯一备份。**

## 当前已实现能力

- **离线登录门禁与原生密钥托管**：冷启动与锁屏/超时后必须先经本地登录页解锁，密钥（32B VMK）仅在原生 Kotlin 内存托管，不经 Dart 字符串或明文偏好保存；密码槽采用定长双槽结构（Argon2id + AES-256-GCM），修改密码支持崩溃可恢复原子替换且不重加密视频。
- **防其他 App 扫描与系统备份排除**：所有密码槽与 SQLCipher 空间数据库强制落在 Android 内部私有目录 `noBackupFilesDir`（`/data/user/0/<包名>/no_backup/`），严禁写入 `/Android/data/` 等外部存储；配置 `android:allowBackup="false"`、`fullBackupContent` 与 `dataExtractionRules` 排除全部云备份与设备迁移；关闭 SQLCipher 前执行 `PRAGMA wal_checkpoint(TRUNCATE)`。
- **隐私遮罩、自动锁定与窗口防录屏**：窗口启用 `FLAG_SECURE`，原生 Media3 `SurfaceView` 在挂载前显式设置 `setSecure(true)`；切后台立刻显示隐私遮罩并按单调时钟核验宽限期（默认“立即”，可选 30 秒 / 1 分钟 / 5 分钟）；监听 `ACTION_SCREEN_OFF` 在系统锁屏时零宽限立即锁定并释放播放器。
- **双内核本地播放**：默认使用 Media3 原生 `PlayerView / SurfaceView`，检测到不支持的视频或无受支持音轨（如 DTS / TrueHD）时自动切换一次 `libmpv`（`media_kit` LGPL），AVI/RMVB/FLV/WMV/ASF 优先使用 MPV。

## 开发与构建

本机使用 Flutter 3.50.4、Dart 3.14.4、JDK 17、Android SDK / Build Tools 36 和 NDK 28.2.13676358。主要原生依赖包括 Media3 1.9.2、`media_kit` 1.2.6、`sqlcipher-android` 4.22.0、`androidx.sqlite` 2.7.0 与 `argon2kt` 1.6.0。

在仓库根目录配置好 `C:\opt` 工具链后执行：

```powershell
flutter analyze
flutter test
Push-Location android; .\gradlew.bat :app:testDebugUnitTest; Pop-Location
flutter build apk --debug --target-platform android-arm64
```

开发包输出路径：`build/app/outputs/flutter-apk/app-debug.apk`（仅 `arm64-v8a`，未配置发布签名）。

## 下一步（Phase 1C & Phase 1D）

1. 实现 `.vpriv` v1 加密容器读写、HKDF 四子密钥隔离与全 96B 文件头认证，完成跨实现样本互操作与无数据库读回验证（Phase 1C 仅复制入库 + 内存流式解密播放 + 解密导出）。
2. 在真机完成 HDR10 / HLG / Dolby Vision 输出路径、SQLCipher 真机挂载、系统锁屏与防扫描实测验证。
3. 通过故障恢复与删除授权测试后，在 Phase 1D 按已验证来源开放“校验后删除原片”。
