import 'package:flutter/foundation.dart' show kDebugMode;
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:material_ui/material_ui.dart';

import '../auth/auth_controller.dart';
import '../auth/vault_service.dart';
import '../update/app_updater.dart';
import '../vault/vault_controller.dart';

class SettingsPage extends ConsumerWidget {
  const SettingsPage({super.key});

  static const _graceOptions = <(int, String)>[
    (0, '立即'),
    (30, '30 秒'),
    (60, '1 分钟'),
    (300, '5 分钟'),
  ];

  Future<void> _showChangePasswordDialog(BuildContext context) async {
    final updated = await showDialog<bool>(
      context: context,
      barrierDismissible: false,
      builder: (_) => const _ChangePasswordDialog(),
    );
    if (updated == true && context.mounted) {
      ScaffoldMessenger.of(
        context,
      ).showSnackBar(const SnackBar(content: Text('登录密码已更新。')));
    }
  }

  Future<void> _showDecoySpaceDialog(BuildContext context) async {
    final msg = await showDialog<String>(
      context: context,
      barrierDismissible: false,
      builder: (_) => const _DecoySpaceDialog(),
    );
    if (msg != null && context.mounted) {
      ScaffoldMessenger.of(context)
        ..clearSnackBars()
        ..showSnackBar(SnackBar(content: Text(msg)));
    }
  }

  Future<void> _runHealthCheck(BuildContext context, WidgetRef ref) async {
    try {
      final report = await ref
          .read(vaultProvider.notifier)
          .runHealthCheckAndRebuild();
      if (!context.mounted || report == null) return;
      await showDialog<void>(
        context: context,
        builder: (ctx) => AlertDialog(
          title: const Text('空间健康检查报告'),
          content: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text('健康条目：${report.healthyCount}'),
              Text('已重建索引：${report.rebuiltCount}'),
              Text('缺失条目：${report.missingCount}'),
              Text('损坏文件（已保留）：${report.corruptedCount}'),
              Text('清理中断残片：${report.tempCleanedCount}'),
              Text('待核对删除：${report.pendingDeleteCount}'),
            ],
          ),
          actions: [
            if (report.pendingDeleteCount > 0)
              TextButton(
                key: const Key('reconcile_pending_deletes_btn'),
                onPressed: () async {
                  Navigator.pop(ctx);
                  final reconciled = await ref
                      .read(vaultProvider.notifier)
                      .reconcilePendingDeletes();
                  if (context.mounted) {
                    ScaffoldMessenger.of(context)
                      ..clearSnackBars()
                      ..showSnackBar(
                        SnackBar(
                          content: Text('已核对 ${reconciled.length} 项未决删除请求状态。'),
                        ),
                      );
                  }
                },
                child: const Text('核对未决删除结果'),
              ),
            TextButton(
              onPressed: () => Navigator.pop(ctx),
              child: const Text('知道了'),
            ),
          ],
        ),
      );
    } catch (_) {
      if (context.mounted) {
        ScaffoldMessenger.of(context)
          ..clearSnackBars()
          ..showSnackBar(const SnackBar(content: Text('空间健康检查失败，请重试。')));
      }
    }
  }

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final auth = ref.watch(authProvider);
    final updateState = ref.watch(appUpdateProvider);
    return Scaffold(
      appBar: AppBar(title: const Text('安全与隐私设置')),
      body: SafeArea(
        child: Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 700),
            child: SingleChildScrollView(
              padding: const EdgeInsets.fromLTRB(20, 16, 20, 32),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  const Text(
                    '自动锁定宽限',
                    style: TextStyle(fontSize: 16, fontWeight: FontWeight.w700),
                  ),
                  const SizedBox(height: 6),
                  const Text(
                    '切到后台时立即启用隐私遮罩；系统锁屏始终立即锁定，不享受宽限。',
                    style: TextStyle(fontSize: 13, color: Color(0xffa1a9b3)),
                  ),
                  const SizedBox(height: 12),
                  Wrap(
                    spacing: 8,
                    runSpacing: 8,
                    children: [
                      for (final (seconds, label) in _graceOptions)
                        ChoiceChip(
                          label: Text(label),
                          selected: auth.autoLockSeconds == seconds,
                          onSelected: (_) => ref
                              .read(authProvider.notifier)
                              .setAutoLockSeconds(seconds),
                        ),
                    ],
                  ),
                  const SizedBox(height: 24),
                  if (auth.biometricAvailable)
                    SwitchListTile(
                      key: const Key('settings_biometric_switch'),
                      contentPadding: EdgeInsets.zero,
                      secondary: const Icon(Icons.fingerprint_rounded),
                      title: const Text('生物识别快捷解锁（指纹 / 面容）'),
                      subtitle: const Text(
                        '硬件密钥保护、不存明文密码；系统新增指纹或改密自动失效。开启后快捷解锁将直接进入当前空间。',
                      ),
                      value: auth.biometricEnabled,
                      onChanged: (next) async {
                        final err = await ref
                            .read(authProvider.notifier)
                            .setBiometricEnabled(next);
                        if (!context.mounted) return;
                        if (err != null) {
                          ScaffoldMessenger.of(context)
                            ..clearSnackBars()
                            ..showSnackBar(SnackBar(content: Text(err)));
                        }
                      },
                    ),
                  ListTile(
                    contentPadding: EdgeInsets.zero,
                    leading: const Icon(Icons.password_rounded),
                    title: const Text('修改登录密码'),
                    subtitle: const Text('原子更新密钥槽，失败可恢复原配置'),
                    trailing: const Icon(Icons.chevron_right_rounded),
                    onTap: () => _showChangePasswordDialog(context),
                  ),
                  if (auth.role == 'real')
                    ListTile(
                      contentPadding: EdgeInsets.zero,
                      leading: const Icon(Icons.theater_comedy_outlined),
                      title: const Text('伪装空间管理'),
                      subtitle: const Text('设置独立访客密码进入隔离空间，访客态不暴露任何线索'),
                      trailing: const Icon(Icons.chevron_right_rounded),
                      onTap: () => _showDecoySpaceDialog(context),
                    ),
                  ListTile(
                    contentPadding: EdgeInsets.zero,
                    leading: const Icon(Icons.health_and_safety_outlined),
                    title: const Text('空间健康检查与索引重建'),
                    subtitle: const Text('核验密文完整性、清理中断残片、从密文重建索引并核对未决删除'),
                    trailing: const Icon(Icons.chevron_right_rounded),
                    onTap: () => _runHealthCheck(context, ref),
                  ),
                  ListTile(
                    key: const Key('settings_check_update_btn'),
                    contentPadding: EdgeInsets.zero,
                    leading: const Icon(Icons.system_update_outlined),
                    title: Text(
                      updateState.availableRelease != null
                          ? '发现新版本 v${updateState.availableRelease!.version}'
                          : '检查应用更新（jygyt_web）',
                    ),
                    subtitle: Text(
                      updateState.checking
                          ? '正在检查新版本…'
                          : '当前版本 v${updateState.versionInfo.versionName} (#${updateState.versionInfo.versionCode})',
                    ),
                    trailing: updateState.checking
                        ? const SizedBox(
                            width: 18,
                            height: 18,
                            child: CircularProgressIndicator(strokeWidth: 2),
                          )
                        : const Icon(Icons.chevron_right_rounded),
                    onTap: updateState.checking
                        ? null
                        : () async {
                            try {
                              final res = await ref
                                  .read(appUpdateProvider.notifier)
                                  .checkForUpdate();
                              if (!context.mounted) return;
                              if (res.hasUpdate && res.release != null) {
                                await showAppUpdateDialog(
                                  context,
                                  ref,
                                  res.release!,
                                );
                              } else {
                                ScaffoldMessenger.of(context)
                                  ..clearSnackBars()
                                  ..showSnackBar(
                                    SnackBar(
                                      content: Text(
                                        '当前已是最新版本（v${res.currentVersion} #${res.currentVersionCode}）。',
                                      ),
                                    ),
                                  );
                              }
                            } catch (_) {
                              if (context.mounted) {
                                ScaffoldMessenger.of(context)
                                  ..clearSnackBars()
                                  ..showSnackBar(
                                    const SnackBar(
                                      content: Text('检查更新失败，请检查网络或更新服务器状态。'),
                                    ),
                                  );
                              }
                            }
                          },
                  ),
                  if (kDebugMode)
                    ListTile(
                      contentPadding: EdgeInsets.zero,
                      leading: const Icon(Icons.bug_report_outlined),
                      title: const Text('查看上次 Debug 脱敏崩溃堆栈'),
                      subtitle: const Text('仅记录异常类名与行号，不含文件名与密钥'),
                      trailing: const Icon(Icons.chevron_right_rounded),
                      onTap: () async {
                        final trace = await ref
                            .read(vaultServiceProvider)
                            .readDebugCrash(manual: true);
                        if (!context.mounted) return;
                        await showDialog<void>(
                          context: context,
                          builder: (ctx) => AlertDialog(
                            title: const Text('上次原生崩溃堆栈（已脱敏）'),
                            content: SingleChildScrollView(
                              child: SelectableText(
                                trace ?? '暂无记录到的崩溃堆栈。',
                                style: const TextStyle(fontSize: 12),
                              ),
                            ),
                            actions: [
                              TextButton(
                                onPressed: () => Navigator.pop(ctx),
                                child: const Text('关闭'),
                              ),
                            ],
                          ),
                        );
                      },
                    ),
                  const Divider(height: 28),
                  const Text(
                    '本地存储与防丢声明',
                    style: TextStyle(fontSize: 16, fontWeight: FontWeight.w700),
                  ),
                  const SizedBox(height: 8),
                  const Text(
                    '• 所有私密配置与加密数据库均存于本机应用内部私有沙盒，其他应用、系统相册与电脑 USB 均无法扫描。\n'
                    '• 已禁用系统自动备份与设备迁移规则，默认启用窗口与视频层防截屏保护。\n'
                    '• 本应用为单机离线模式，不提供云端密码找回。卸载应用、清除应用数据、换机或遗忘密码可能导致数据永久丢失。',
                    style: TextStyle(
                      fontSize: 13,
                      color: Color(0xffcfd6df),
                      height: 1.65,
                    ),
                  ),
                  const Divider(height: 28),
                  const Text(
                    '开源协议声明',
                    style: TextStyle(fontSize: 16, fontWeight: FontWeight.w700),
                  ),
                  const SizedBox(height: 8),
                  const Text(
                    '• AndroidX Media3 (ExoPlayer + HLS) — Apache-2.0\n'
                    '• media_kit / libmpv / FFmpeg — MIT + LGPL-2.1 / LGPL-3.0\n'
                    '• SQLCipher for Android — BSD License\n'
                    '• smbj (SMB2/SMB3 Client) — Apache-2.0\n'
                    '• argon2kt — MIT License\n'
                    '• Flutter / Dart / Riverpod / GoRouter — BSD-3 / MIT',
                    style: TextStyle(
                      fontSize: 13,
                      color: Color(0xffa1a9b3),
                      height: 1.65,
                    ),
                  ),
                  const SizedBox(height: 28),
                  FilledButton.icon(
                    onPressed: () => ref.read(authProvider.notifier).lockNow(),
                    icon: const Icon(Icons.lock_rounded),
                    label: const Text('立即锁定'),
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}

class _ChangePasswordDialog extends ConsumerStatefulWidget {
  const _ChangePasswordDialog();

  @override
  ConsumerState<_ChangePasswordDialog> createState() =>
      _ChangePasswordDialogState();
}

class _ChangePasswordDialogState extends ConsumerState<_ChangePasswordDialog> {
  final _currentCtrl = TextEditingController();
  final _nextCtrl = TextEditingController();
  final _confirmCtrl = TextEditingController();
  String? _error;
  bool _submitting = false;

  @override
  void dispose() {
    _currentCtrl.dispose();
    _nextCtrl.dispose();
    _confirmCtrl.dispose();
    super.dispose();
  }

  Future<void> _submit() async {
    if (_nextCtrl.text.length < 4) {
      setState(() => _error = '新密码至少 4 位。');
      return;
    }
    if (_nextCtrl.text != _confirmCtrl.text) {
      setState(() => _error = '两次输入的新密码不一致。');
      return;
    }
    setState(() {
      _submitting = true;
      _error = null;
    });
    final failure = await ref
        .read(authProvider.notifier)
        .changePassword(
          currentPassword: _currentCtrl.text,
          newPassword: _nextCtrl.text,
        );
    if (!mounted) return;
    if (failure == null) {
      Navigator.pop(context, true);
    } else {
      setState(() {
        _submitting = false;
        _error = failure;
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      title: const Text('修改登录密码'),
      content: SingleChildScrollView(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            const Text(
              '仅重包密钥配置，不会重加密已有视频文件。',
              style: TextStyle(fontSize: 12, color: Colors.white70),
            ),
            const SizedBox(height: 12),
            TextField(
              key: const Key('change_current_password'),
              controller: _currentCtrl,
              obscureText: true,
              enabled: !_submitting,
              decoration: const InputDecoration(
                labelText: '当前密码',
                border: OutlineInputBorder(),
              ),
            ),
            const SizedBox(height: 10),
            TextField(
              key: const Key('change_new_password'),
              controller: _nextCtrl,
              obscureText: true,
              enabled: !_submitting,
              decoration: const InputDecoration(
                labelText: '新密码（建议 8 位以上）',
                border: OutlineInputBorder(),
              ),
            ),
            const SizedBox(height: 10),
            TextField(
              key: const Key('change_confirm_password'),
              controller: _confirmCtrl,
              obscureText: true,
              enabled: !_submitting,
              decoration: const InputDecoration(
                labelText: '确认新密码',
                border: OutlineInputBorder(),
              ),
            ),
            if (_error != null) ...[
              const SizedBox(height: 10),
              Text(
                _error!,
                style: const TextStyle(color: Color(0xffff8a80), fontSize: 13),
              ),
            ],
          ],
        ),
      ),
      actions: [
        TextButton(
          onPressed: _submitting ? null : () => Navigator.pop(context, false),
          child: const Text('取消'),
        ),
        FilledButton(
          key: const Key('change_password_submit'),
          onPressed: _submitting ? null : _submit,
          child: Text(_submitting ? '正在更新…' : '保存新密码'),
        ),
      ],
    );
  }
}

class _DecoySpaceDialog extends ConsumerStatefulWidget {
  const _DecoySpaceDialog();

  @override
  ConsumerState<_DecoySpaceDialog> createState() => _DecoySpaceDialogState();
}

class _DecoySpaceDialogState extends ConsumerState<_DecoySpaceDialog> {
  final _realCtrl = TextEditingController();
  final _decoyCtrl = TextEditingController();
  final _confirmCtrl = TextEditingController();
  String? _error;
  bool _submitting = false;

  @override
  void dispose() {
    _realCtrl.dispose();
    _decoyCtrl.dispose();
    _confirmCtrl.dispose();
    super.dispose();
  }

  Future<void> _saveDecoy() async {
    if (_realCtrl.text.isEmpty) {
      setState(() => _error = '请输入当前主登录密码。');
      return;
    }
    if (_decoyCtrl.text.length < 4) {
      setState(() => _error = '伪装密码至少 4 位。');
      return;
    }
    if (_decoyCtrl.text != _confirmCtrl.text) {
      setState(() => _error = '两次输入的伪装密码不一致。');
      return;
    }
    setState(() {
      _submitting = true;
      _error = null;
    });
    final failure = await ref
        .read(authProvider.notifier)
        .configureDecoyPassword(
          realPassword: _realCtrl.text,
          decoyPassword: _decoyCtrl.text,
        );
    if (!mounted) return;
    if (failure == null) {
      Navigator.pop(context, '伪装空间密码已启用，输入该密码将进入独立访客空间。');
    } else {
      setState(() {
        _submitting = false;
        _error = failure;
      });
    }
  }

  Future<void> _disableDecoy() async {
    if (_realCtrl.text.isEmpty) {
      setState(() => _error = '停用前请先输入主登录密码验证。');
      return;
    }
    setState(() {
      _submitting = true;
      _error = null;
    });
    final failure = await ref
        .read(authProvider.notifier)
        .disableDecoySpace(realPassword: _realCtrl.text);
    if (!mounted) return;
    if (failure == null) {
      Navigator.pop(context, '已停用伪装空间密码。');
    } else {
      setState(() {
        _submitting = false;
        _error = failure;
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      title: const Text('伪装空间管理'),
      content: SingleChildScrollView(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            const Text(
              '用独立密码登录将挂载完全隔离的加密库与目录，界面与普通播放器一致，不显示任何伪装入口或真实空间数据。',
              style: TextStyle(fontSize: 12, color: Colors.white70),
            ),
            const SizedBox(height: 12),
            TextField(
              key: const Key('decoy_real_password'),
              controller: _realCtrl,
              obscureText: true,
              enabled: !_submitting,
              decoration: const InputDecoration(
                labelText: '当前主登录密码',
                border: OutlineInputBorder(),
              ),
            ),
            const SizedBox(height: 10),
            TextField(
              key: const Key('decoy_new_password'),
              controller: _decoyCtrl,
              obscureText: true,
              enabled: !_submitting,
              decoration: const InputDecoration(
                labelText: '伪装/访客密码（不可与主密码相同）',
                border: OutlineInputBorder(),
              ),
            ),
            const SizedBox(height: 10),
            TextField(
              key: const Key('decoy_confirm_password'),
              controller: _confirmCtrl,
              obscureText: true,
              enabled: !_submitting,
              decoration: const InputDecoration(
                labelText: '确认伪装密码',
                border: OutlineInputBorder(),
              ),
            ),
            if (_error != null) ...[
              const SizedBox(height: 10),
              Text(
                _error!,
                style: const TextStyle(color: Color(0xffff8a80), fontSize: 13),
              ),
            ],
          ],
        ),
      ),
      actions: [
        TextButton(
          onPressed: _submitting ? null : _disableDecoy,
          child: const Text('停用伪装'),
        ),
        TextButton(
          onPressed: _submitting ? null : () => Navigator.pop(context),
          child: const Text('取消'),
        ),
        FilledButton(
          key: const Key('decoy_save_submit'),
          onPressed: _submitting ? null : _saveDecoy,
          child: Text(_submitting ? '正在保存…' : '保存伪装密码'),
        ),
      ],
    );
  }
}
