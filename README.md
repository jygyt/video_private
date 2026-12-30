# Video Private · Android 私密双空间与全格式本地播放器

这是 [设计文档](docs/superpowers/specs/2026-12-30-video-private-design.md) 中 **Phase 1A–1D + Phase 2** 的完整 Android 实现进度。

## 当前已实现能力

- **离线登录、伪装双空间与防扫描隔离（Phase 1B + Phase 2）**：
  - 冷启动、系统锁屏（`ACTION_SCREEN_OFF` 零宽限）及后台超时强制返回登录页；32B VMK 仅原生内存托管，配置与 SQLCipher 4.22 加密库强制存储在内部私有沙盒 `noBackupFilesDir`（严禁 `/Android/data/` 外部目录与明文 `SharedPreferences`），全面排除云备份与设备迁移，窗口 `FLAG_SECURE` + 原生 `SurfaceView.setSecure(true)`。
  - **伪装双空间（`A04`）**：主空间设置页可配置/停用独立访客密码（禁止与主密码相同，固定 384 字节双槽文件大小不变）；用访客密码解锁后挂载独立加密目录与独立 SQLCipher 数据库，界面与普通播放器一致、零伪装线索、锁定时自动清理跨空间 `SnackBar`。
- **本地全盘 / 浏览器下载 / M3U8 聚合扫描与分享导入（Phase 2）**：
  - 内置扫描中心支持按 **全部 / 浏览器下载 / M3U8 缓存** 筛选，自动把本地 `.m3u8` 与几百个 `.ts` 碎片（含本地 AES-128 `#EXT-X-KEY`）聚合成单条视频并流式加密合并为一个 `.vpriv`，支持空间内按 SHA-256 + 长度自动去重（跳过重复绝不删原片）。
  - 支持从第三方浏览器/应用经系统「分享 / 打开方式（`ACTION_SEND` / `ACTION_SEND_MULTIPLE` / `ACTION_VIEW`）」唤起，解锁后再确认以仅复制方式导入当前空间。
- **`.vpriv` v1 加密容器、故障恢复与全量复核删原片（Phase 1C + 1D）**：
  - 64 KiB AES-256-GCM 分块、`HKDF-SHA256` 四子密钥域隔离、完整 96 字节头 AAD 认证、Media3 原生 `VprivAwareDataSourceFactory` 直读 + MPV `127.0.0.1:0` 令牌代理、逐字节一致解密导出、健康检查/无库重建索引（`R01–R03`）与禁回收站永久删原片（`D01–D04`）。
- **影院级双内核播控（Phase 1A + Phase 2）**：
  - Media3（含 `media3-exoplayer-hls`）原生 `SurfaceView` 优先，遇不支持视频或无受支持音轨自动切 `libmpv`；支持左侧上下滑调亮度、右侧上下滑调音量、左右横滑快进退预览、长按临时 `2.0×` 倍速、锁屏防误触、横竖屏一键切换与画面比例（适应/铺满/拉伸）。
- **Debug 自动脱敏崩溃堆栈弹窗**：Debug 构建内置三层捕获（Kotlin 未捕获异常 + Android 11+ `ApplicationExitInfo` 原生退出回溯 + Dart 异常），闪退重开即在首屏自动弹窗并支持一键复制脱敏堆栈（Release 构建关闭）。

## 开发与构建

```powershell
flutter analyze
flutter test
Push-Location android; .\gradlew.bat :app:testDebugUnitTest; Pop-Location
flutter build apk --debug --target-platform android-arm64
```

开发包输出路径：`build/app/outputs/flutter-apk/app-debug.apk`（仅 `arm64-v8a`）。

## 下一步

1. **真机闪退根因秒级闭环**：安装当前最新 Debug 包复现一次，把自动弹出的脱敏崩溃堆栈贴给我即可立即精准修复。
2. **Phase 3（NAS 高清片源）**：接入 WebDAV / HTTPS 直链与 SMB v2/v3 只读流式播放及 16–32 MiB 环形预读缓冲，补齐普通媒体画中画（PiP）与后台纯音频播放。
