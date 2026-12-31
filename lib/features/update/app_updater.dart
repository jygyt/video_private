import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:material_ui/material_ui.dart';

class AppVersionInfo {
  const AppVersionInfo({
    this.versionName = '0.2.0',
    this.versionCode = 2,
    this.serverUrl = 'http://222.30.195.143:8080',
  });

  final String versionName;
  final int versionCode;
  final String serverUrl;

  factory AppVersionInfo.fromMap(Map<Object?, Object?> map) => AppVersionInfo(
    versionName: (map['versionName'] as String?) ?? '0.2.0',
    versionCode: (map['versionCode'] as num?)?.toInt() ?? 2,
    serverUrl: (map['serverUrl'] as String?) ?? 'http://222.30.195.143:8080',
  );
}

class AppRelease {
  const AppRelease({
    required this.id,
    required this.version,
    required this.versionCode,
    required this.arch,
    required this.fileName,
    required this.fileSize,
    required this.sha256,
    required this.changelog,
    required this.forceUpdate,
    required this.downloadUrl,
  });

  final int id;
  final String version;
  final int versionCode;
  final String arch;
  final String fileName;
  final int fileSize;
  final String sha256;
  final String changelog;
  final bool forceUpdate;
  final String downloadUrl;

  String get sizeLabel => fileSize >= 1 << 20
      ? '${(fileSize / (1 << 20)).toStringAsFixed(1)} MB'
      : '${(fileSize / (1 << 10)).toStringAsFixed(0)} KB';

  factory AppRelease.fromMap(Map<Object?, Object?> map) => AppRelease(
    id: (map['id'] as num?)?.toInt() ?? 0,
    version: (map['version'] as String?) ?? '',
    versionCode: (map['versionCode'] as num?)?.toInt() ?? 0,
    arch: (map['arch'] as String?) ?? 'arm64',
    fileName: (map['fileName'] as String?) ?? '',
    fileSize: (map['fileSize'] as num?)?.toInt() ?? 0,
    sha256: (map['sha256'] as String?) ?? '',
    changelog: (map['changelog'] as String?) ?? '',
    forceUpdate: map['forceUpdate'] == true,
    downloadUrl: (map['downloadUrl'] as String?) ?? '',
  );
}

class AppUpdateCheckResult {
  const AppUpdateCheckResult({
    required this.currentVersion,
    required this.currentVersionCode,
    required this.hasUpdate,
    this.release,
  });

  final String currentVersion;
  final int currentVersionCode;
  final bool hasUpdate;
  final AppRelease? release;

  factory AppUpdateCheckResult.fromMap(Map<Object?, Object?> map) {
    final rawRel = map['release'];
    return AppUpdateCheckResult(
      currentVersion: (map['currentVersion'] as String?) ?? '0.2.0',
      currentVersionCode: (map['currentVersionCode'] as num?)?.toInt() ?? 2,
      hasUpdate: map['hasUpdate'] == true,
      release: rawRel is Map<Object?, Object?>
          ? AppRelease.fromMap(rawRel)
          : null,
    );
  }
}

class AppUpdateException implements Exception {
  const AppUpdateException(this.code, [this.message]);
  final String code;
  final String? message;
}

abstract class AppUpdateService {
  void setProgressListener(void Function(int percent)? listener);
  Future<AppVersionInfo> getVersionInfo();
  Future<AppUpdateCheckResult> checkUpdate();
  Future<void> downloadAndInstall(AppRelease release);
}

class MethodChannelAppUpdateService implements AppUpdateService {
  static const _channel = MethodChannel('vp/updater');
  static const _events = MethodChannel('vp/updater_events');
  void Function(int percent)? _onProgress;

  @override
  void setProgressListener(void Function(int percent)? listener) {
    _onProgress = listener;
    if (listener == null) {
      _events.setMethodCallHandler(null);
      return;
    }
    _events.setMethodCallHandler((call) async {
      if (call.method == 'progress' && call.arguments is Map) {
        final pct = ((call.arguments as Map)['percent'] as num?)?.toInt() ?? 0;
        _onProgress?.call(pct.clamp(0, 100));
      }
    });
  }

  @override
  Future<AppVersionInfo> getVersionInfo() async {
    try {
      final map = await _channel.invokeMethod<Map<Object?, Object?>>(
        'getVersionInfo',
      );
      return map == null ? const AppVersionInfo() : AppVersionInfo.fromMap(map);
    } on MissingPluginException {
      return const AppVersionInfo();
    }
  }

  @override
  Future<AppUpdateCheckResult> checkUpdate() async {
    try {
      final map = await _channel.invokeMethod<Map<Object?, Object?>>(
        'checkUpdate',
      );
      if (map == null) {
        return const AppUpdateCheckResult(
          currentVersion: '0.2.0',
          currentVersionCode: 2,
          hasUpdate: false,
        );
      }
      return AppUpdateCheckResult.fromMap(map);
    } on MissingPluginException {
      return const AppUpdateCheckResult(
        currentVersion: '0.2.0',
        currentVersionCode: 2,
        hasUpdate: false,
      );
    } on PlatformException catch (e) {
      throw AppUpdateException(e.code, e.message);
    }
  }

  @override
  Future<void> downloadAndInstall(AppRelease release) async {
    try {
      await _channel.invokeMethod<void>('downloadAndInstall', {
        'downloadUrl': release.downloadUrl,
        'sha256': release.sha256,
        'fileSize': release.fileSize,
      });
    } on PlatformException catch (e) {
      throw AppUpdateException(e.code, e.message);
    }
  }
}

final appUpdateServiceProvider = Provider<AppUpdateService>(
  (_) => MethodChannelAppUpdateService(),
);

class AppUpdateState {
  const AppUpdateState({
    this.versionInfo = const AppVersionInfo(),
    this.availableRelease,
    this.checking = false,
    this.downloading = false,
    this.downloadPercent = 0,
    this.dismissedVersionCode,
  });

  final AppVersionInfo versionInfo;
  final AppRelease? availableRelease;
  final bool checking;
  final bool downloading;
  final int downloadPercent;
  final int? dismissedVersionCode;

  bool get showBanner =>
      availableRelease != null &&
      (availableRelease!.forceUpdate ||
          dismissedVersionCode != availableRelease!.versionCode);

  AppUpdateState copyWith({
    AppVersionInfo? versionInfo,
    AppRelease? availableRelease,
    bool clearRelease = false,
    bool? checking,
    bool? downloading,
    int? downloadPercent,
    int? dismissedVersionCode,
  }) => AppUpdateState(
    versionInfo: versionInfo ?? this.versionInfo,
    availableRelease: clearRelease
        ? null
        : (availableRelease ?? this.availableRelease),
    checking: checking ?? this.checking,
    downloading: downloading ?? this.downloading,
    downloadPercent: downloadPercent ?? this.downloadPercent,
    dismissedVersionCode: dismissedVersionCode ?? this.dismissedVersionCode,
  );
}

final appUpdateProvider = NotifierProvider<AppUpdateController, AppUpdateState>(
  AppUpdateController.new,
);

class AppUpdateController extends Notifier<AppUpdateState> {
  bool _autoChecked = false;

  AppUpdateService get _service => ref.read(appUpdateServiceProvider);

  @override
  AppUpdateState build() {
    final service = ref.read(appUpdateServiceProvider);
    service.setProgressListener((pct) {
      if (ref.mounted) state = state.copyWith(downloadPercent: pct);
    });
    ref.onDispose(() => service.setProgressListener(null));
    Future.microtask(_loadVersionInfo);
    return const AppUpdateState();
  }

  Future<void> _loadVersionInfo() async {
    try {
      final info = await _service.getVersionInfo();
      if (ref.mounted) state = state.copyWith(versionInfo: info);
    } catch (_) {}
  }

  Future<void> checkOnceSilently() async {
    if (_autoChecked || state.checking) return;
    _autoChecked = true;
    try {
      final res = await _service.checkUpdate();
      if (!ref.mounted) return;
      state = state.copyWith(
        versionInfo: AppVersionInfo(
          versionName: res.currentVersion,
          versionCode: res.currentVersionCode,
          serverUrl: state.versionInfo.serverUrl,
        ),
        availableRelease: res.hasUpdate ? res.release : null,
        clearRelease: !res.hasUpdate,
      );
    } catch (_) {
      // Silent background check never disturbs offline usage.
    }
  }

  Future<AppUpdateCheckResult> checkForUpdate() async {
    state = state.copyWith(checking: true);
    try {
      final res = await _service.checkUpdate();
      if (ref.mounted) {
        state = state.copyWith(
          checking: false,
          versionInfo: AppVersionInfo(
            versionName: res.currentVersion,
            versionCode: res.currentVersionCode,
            serverUrl: state.versionInfo.serverUrl,
          ),
          availableRelease: res.hasUpdate ? res.release : null,
          clearRelease: !res.hasUpdate,
        );
      }
      return res;
    } catch (_) {
      if (ref.mounted) state = state.copyWith(checking: false);
      rethrow;
    }
  }

  void dismissBanner() {
    final rel = state.availableRelease;
    if (rel != null && !rel.forceUpdate) {
      state = state.copyWith(dismissedVersionCode: rel.versionCode);
    }
  }

  Future<String?> downloadAndInstall(AppRelease release) async {
    if (state.downloading) return null;
    state = state.copyWith(downloading: true, downloadPercent: 0);
    try {
      await _service.downloadAndInstall(release);
      if (ref.mounted) {
        state = state.copyWith(downloading: false, downloadPercent: 100);
      }
      return null;
    } on AppUpdateException catch (e) {
      if (ref.mounted) state = state.copyWith(downloading: false);
      return switch (e.code) {
        'permission_required' => '已跳转系统设置，请允许「Video Private」安装未知应用后返回再点一次立即更新。',
        'sha256_mismatch' => '安装包 SHA-256 完整性校验失败，已自动删除并阻止安装。',
        'busy' => '已有更新任务正在下载中。',
        _ => '下载安装包失败，请检查网络连接后重试。',
      };
    } catch (_) {
      if (ref.mounted) state = state.copyWith(downloading: false);
      return '下载或安装更新失败，请重试。';
    }
  }
}

Future<void> showAppUpdateDialog(
  BuildContext context,
  WidgetRef ref,
  AppRelease release,
) async {
  await showDialog<void>(
    context: context,
    barrierDismissible: !release.forceUpdate,
    builder: (_) => _AppUpdateDialog(release: release),
  );
}

class _AppUpdateDialog extends ConsumerStatefulWidget {
  const _AppUpdateDialog({required this.release});
  final AppRelease release;

  @override
  ConsumerState<_AppUpdateDialog> createState() => _AppUpdateDialogState();
}

class _AppUpdateDialogState extends ConsumerState<_AppUpdateDialog> {
  String? _statusText;
  bool _isError = false;

  Future<void> _startDownload() async {
    setState(() {
      _statusText = null;
      _isError = false;
    });
    final err = await ref
        .read(appUpdateProvider.notifier)
        .downloadAndInstall(widget.release);
    if (!mounted) return;
    if (err != null) {
      setState(() {
        _statusText = err;
        _isError = true;
      });
    } else {
      setState(() {
        _statusText = '下载并校验完成，正在调起系统安装界面…';
        _isError = false;
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    final updateState = ref.watch(appUpdateProvider);
    final rel = widget.release;
    return AlertDialog(
      title: Text('发现新版本 v${rel.version}'),
      content: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text(
            '版本号：#${rel.versionCode}  ·  大小：${rel.sizeLabel}  ·  ${rel.arch.toUpperCase()}',
            style: const TextStyle(fontSize: 12, color: Color(0xffa1a9b3)),
          ),
          if (rel.changelog.isNotEmpty) ...[
            const SizedBox(height: 12),
            Text(rel.changelog, style: const TextStyle(fontSize: 13, height: 1.5)),
          ],
          if (rel.sha256.isNotEmpty) ...[
            const SizedBox(height: 10),
            Text(
              'SHA-256 校验已启用（${rel.sha256.substring(0, rel.sha256.length.clamp(0, 12))}…）',
              style: const TextStyle(fontSize: 11, color: Color(0xffa5efd7)),
            ),
          ],
          if (updateState.downloading) ...[
            const SizedBox(height: 14),
            LinearProgressIndicator(
              value: updateState.downloadPercent > 0
                  ? updateState.downloadPercent / 100.0
                  : null,
            ),
            const SizedBox(height: 6),
            Text(
              '正在下载更新包… ${updateState.downloadPercent}%',
              style: const TextStyle(fontSize: 12),
            ),
          ],
          if (_statusText != null) ...[
            const SizedBox(height: 10),
            Text(
              _statusText!,
              style: TextStyle(
                fontSize: 12,
                color: _isError
                    ? const Color(0xffff8a80)
                    : const Color(0xffa5efd7),
              ),
            ),
          ],
        ],
      ),
      actions: [
        if (!rel.forceUpdate && !updateState.downloading)
          TextButton(
            onPressed: () => Navigator.pop(context),
            child: const Text('稍后再说'),
          ),
        FilledButton(
          key: const Key('update_download_submit'),
          onPressed: updateState.downloading ? null : _startDownload,
          child: Text(updateState.downloading ? '下载中…' : '立即下载更新'),
        ),
      ],
    );
  }
}
