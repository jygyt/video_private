# Video Private · Android 本地播放预览

这是 [设计文档](docs/superpowers/specs/2026-12-30-video-private-design.md) 中 Phase 1A 的普通播放原型。**当前版本不提供私密库、密码登录、加密导入、原片删除或 NAS 功能，不能用作加密存储或备份。**

## 使用

- 面向 Android 8.0 及以上的 ARM64 手机。点「选择视频」打开系统文件选择器；遇到未被识别为视频的文件，可点「浏览所有文件」。仅接受系统返回的 `content://` 对象，不申请全盘读写权限。
- 单选直接播放，多选加入列表。清空列表只移除本次运行中的条目与播放进度。进程退出后要重新选择文件。
- 点击画面显示或隐藏控件，双击播放或暂停。可拖动进度条、前后跳转 10 秒。在播放设置中选择倍速、内嵌音轨与字幕，或手动切换内核。切到后台后暂停，返回时手动继续。
- 默认使用 Media3 原生 PlayerView / SurfaceView。AVI、RMVB、RM、FLV、WMV、ASF 优先使用 MPV。Media3 明确报告不支持时尝试一次 MPV，普通读取失败不自动切换。切换尽量保留播放位置、倍速和暂停状态，音轨及字幕可能需要重选。
- `FLAG_SECURE` 用于保护窗口，系统备份已关闭。请勿用个人敏感素材测试。调试版包含 Flutter 调试所需的联网权限，未加入账号服务或遥测。

## 开发与构建

本机使用 Flutter 3.50.4、Dart 3.14.4、JDK 17、Android SDK / Build Tools 36 和 NDK 28.2.13676358。依赖版本见 `pubspec.lock` 和 `android/app/build.gradle.kts`，包括 Media3 1.9.2、media_kit 1.2.6、media_kit_video 2.0.1 和 media_kit_libs_android_video 1.3.8。

确保当前终端能找到 Flutter、JDK 17 与 Android SDK。在仓库根目录执行以下命令。

```powershell
flutter doctor -v
flutter pub get
flutter analyze
flutter test
flutter build apk --debug --target-platform android-arm64
```

首次构建或清理后，MPV 插件会从其 GitHub Releases 下载并校验原生依赖。需要访问 Flutter、Pub、Gradle、Google Maven 和 GitHub。当前工作区使用 `pub.flutter-io.cn` 和 `storage.flutter-io.cn` 镜像。开发包路径为 `build/app/outputs/flutter-apk/app-debug.apk`。未配置发布签名。

## 测试边界

Flutter 测试覆盖文件选择与异常、窄屏布局、列表与进度、格式路由和模拟播放交互。测试替身不包含 Android 解码器、硬件显示或系统文件授权。以下真机检查尚未完成。

1. 使用可公开的 MP4、MKV、RMVB 等本地样片确认两个内核可读取系统选择器 URI。取消授权、移动文件或选择损坏文件后应允许返回列表。
2. 播放多音轨与内嵌字幕样片，暂停、拖拽、切换内核、返回列表后续播，检查声音、画面和进度。专项验证 ASS / SSA 特效与字体，再决定 libass 配置。
3. 在支持与不支持 HDR 的设备上分别播放 HDR10、HLG 与不同 Dolby Vision Profile 样片，记录实际解码器、屏幕输出模式与合成路径。仅使用 SurfaceView 不能证明 HDR 已生效。
4. 旋转屏幕、进入后台、锁屏、重复打开同一文件，检查是否出现后台声音、残留预览、重复播放器或文件描述符增长。

后续按设计文档完成设备验证、私密会话、容器互操作、全量回读与故障恢复。已实现的普通播放器不会触发删除原片操作。
