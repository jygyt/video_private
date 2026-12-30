# Video Private · Android 私密双空间、全格式本地与 NAS 高清播放器

这是 [设计文档](docs/superpowers/specs/2026-12-30-video-private-design.md) 中 **Android 全阶段（Phase 1A–1D + Phase 2 + Phase 3）** 的完整实现，现已打通离线登录双空间、防扫描沙盒隔离、`.vpriv` v1 加密库与全量复核删原片、本地/浏览器/M3U8 聚合扫描，以及 NAS（WebDAV + SMB v2/v3）高清流式播放与画中画（PiP）。

## 核心功能一览

- **离线登录、伪装双空间与防扫描隔离（Phase 1B + Phase 2）**：
  - 原生进程级运行时（`VaultAppRuntime`）托管 32B VMK，双槽定长配置（Argon2id + AES-256-GCM）与 SQLCipher 4.22 加密库强制存储在内部私有沙盒 `noBackupFilesDir`（严禁 `/Android/data/` 外部目录与明文 `SharedPreferences`），全面排除云备份与设备迁移；窗口 `FLAG_SECURE` + 原生 Media3 `SurfaceView.setSecure(true)` + 系统锁屏零宽限立即锁定。
  - **伪装双空间（`A04`）**：主空间可配置/停用独立访客密码（禁止同密码，文件大小固定 384 字节不变），访客空间挂载独立目录与独立 SQLCipher 数据库且彻底隐藏伪装管理入口。
- **`.vpriv` v1 加密库、故障恢复与全量复核删原片（Phase 1C + Phase 1D）**：
  - 64 KiB 分块 AES-256-GCM、`HKDF-SHA256` 四子密钥隔离、完整 96B 文件头 AAD 认证；Media3 原生 `vpriv://` 直读 + MPV `127.0.0.1:0` 令牌代理；逐字节一致解密导出、健康检查/无库重建索引（`R01–R03`）与禁回收站全量复核永久删原片（`D01–D04`）。
- **本地全盘 / 浏览器下载 / M3U8 聚合扫描与分享导入（Phase 2）**：
  - 内置扫描中心按 **全部 / 浏览器下载 / M3U8 缓存** 筛选，自动聚合本地 `.m3u8` + `.ts` 碎片（支持本地 AES-128 `#EXT-X-KEY` 内存解密拼合为一个 `.vpriv`），支持内置直接播放免跳系统选择器、空间内自动去重（跳过重复绝不删原片）与系统分享唤起入库。
- **NAS 高清只读片源与画中画/后台音频（Phase 3）**：
  - 支持 **WebDAV / HTTPS** 与 **SMB v2/v3（`smbj` Apache-2.0）** 分空间站点管理（凭据加密存于各自空间 SQLCipher 库）、自签名证书 SHA-256 指纹固定信任与变更拦截、跨主机跳转不转发凭据、明文 HTTP 禁传密码、ETag 变更中止拼接、自动配对同目录外挂字幕与 **16 MiB 有界 LRU 分块预读缓冲**；Media3 原生直读 `nas://`（无需全局放开明文流量），MPV 自动走 `127.0.0.1` 令牌代理。
  - **画中画（PiP）与后台纯音频（`N02`）**：仅对普通本地与 NAS 视频开放，私密 `.vpriv` 视频严格隐藏并禁用；锁定或切空间时立即停止一切播放。
- **影院级双内核播控与 Debug 诊断**：
  - Media3（含 HLS）原生 `SurfaceView` 优先，遇不支持视频或无受支持音轨自动热切 `libmpv`；支持左亮右音、横滑快进退预览、长按临时 `2.0×` 倍速、锁屏防误触、横竖屏一键切换与画面比例（适应/铺满/拉伸）；Debug 构建内置四合一脱敏崩溃诊断与登录页一键查看入口。

## 开发与验证

```powershell
flutter analyze
flutter test
Push-Location android; .\gradlew.bat :app:testDebugUnitTest; Pop-Location
flutter build apk --debug --target-platform android-arm64
```

- 当前自动化验证：**52/52 全部通过**（Flutter 25 项 + Android JUnit 27 项 / 10 个测试套件）。
- 最新 ARM64 包路径：`build/app/outputs/flutter-apk/app-debug.apk`。

## 后续跨端阶段

- **Phase 4（iOS）**：需 macOS + Xcode 环境，接入 `UiKitView` / `AVPlayer`（原生 HDR10/杜比视界直出）+ `media_kit_libs_ios_video`、Keychain/Face ID 与 `Application Support` 防扫描存储。
- **Phase 5（HarmonyOS NEXT）**：需 OpenHarmony Flutter 工具链与 DevEco Studio，接入 `XComponent` / `AVPlayer` + `@mpv-ohos/mpv-arkts` 与 HUKS/UserAuth。
