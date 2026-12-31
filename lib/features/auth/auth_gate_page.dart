import 'package:flutter/foundation.dart' show kDebugMode;
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:material_ui/material_ui.dart';

import 'auth_controller.dart';
import 'vault_service.dart';

class AuthGatePage extends ConsumerStatefulWidget {
  const AuthGatePage({super.key});

  @override
  ConsumerState<AuthGatePage> createState() => _AuthGatePageState();
}

class _AuthGatePageState extends ConsumerState<AuthGatePage> {
  final _nameCtrl = TextEditingController(text: '本地空间');
  final _passwordCtrl = TextEditingController();
  final _confirmCtrl = TextEditingController();
  bool _obscure = true;
  bool _acknowledgedRisk = false;
  String? _localError;

  @override
  void dispose() {
    _nameCtrl.dispose();
    _passwordCtrl.dispose();
    _confirmCtrl.dispose();
    super.dispose();
  }

  Future<void> _submitSetup() async {
    final pwd = _passwordCtrl.text;
    final confirm = _confirmCtrl.text;
    if (pwd.length < 4) {
      setState(() => _localError = '请输入至少 4 位密码（推荐使用 8 位以上长口令）。');
      return;
    }
    if (pwd != confirm) {
      setState(() => _localError = '两次输入的密码不一致。');
      return;
    }
    if (!_acknowledgedRisk) {
      setState(() => _localError = '请先勾选确认单机存储与防丢说明。');
      return;
    }
    setState(() => _localError = null);
    final ok = await ref
        .read(authProvider.notifier)
        .setup(displayName: _nameCtrl.text, password: pwd);
    if (ok && mounted) {
      _passwordCtrl.clear();
      _confirmCtrl.clear();
    }
  }

  Future<void> _submitUnlock() async {
    final pwd = _passwordCtrl.text;
    if (pwd.isEmpty) {
      setState(() => _localError = '请输入登录密码。');
      return;
    }
    setState(() => _localError = null);
    final ok = await ref.read(authProvider.notifier).unlock(pwd);
    if (mounted) _passwordCtrl.clear();
    if (!ok && mounted) {
      setState(() {});
    }
  }

  @override
  Widget build(BuildContext context) {
    final auth = ref.watch(authProvider);
    final accent = Theme.of(context).colorScheme.primary;
    final error = _localError ?? auth.errorMessage;

    return Scaffold(
      appBar: kDebugMode
          ? AppBar(
              backgroundColor: Colors.transparent,
              elevation: 0,
              actions: [
                TextButton.icon(
                  onPressed: () async {
                    final dump = await ref
                        .read(vaultServiceProvider)
                        .readDebugCrash(manual: true);
                    if (!context.mounted) return;
                    await showDialog<void>(
                      context: context,
                      builder: (ctx) => AlertDialog(
                        title: const Text('Debug 诊断轨迹与崩溃日志（已脱敏）'),
                        content: SizedBox(
                          width: 380,
                          height: 420,
                          child: SingleChildScrollView(
                            child: SelectableText(
                              dump ?? '暂无日志。',
                              style: const TextStyle(
                                fontSize: 11,
                                fontFamily: 'monospace',
                              ),
                            ),
                          ),
                        ),
                        actions: [
                          if (dump != null)
                            TextButton(
                              onPressed: () {
                                Clipboard.setData(ClipboardData(text: dump));
                              },
                              child: const Text('复制全部'),
                            ),
                          TextButton(
                            onPressed: () => Navigator.pop(ctx),
                            child: const Text('关闭'),
                          ),
                        ],
                      ),
                    );
                  },
                  icon: const Icon(Icons.bug_report_outlined, size: 18),
                  label: const Text('崩溃诊断', style: TextStyle(fontSize: 12)),
                ),
              ],
            )
          : null,
      body: SafeArea(
        child: Center(
          child: SingleChildScrollView(
            padding: const EdgeInsets.symmetric(horizontal: 24, vertical: 32),
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 420),
              child: switch (auth.phase) {
                AuthPhase.loading => const Center(
                  child: CircularProgressIndicator(),
                ),
                AuthPhase.corrupted => _corruptedView(auth, accent),
                AuthPhase.uninitialized => _setupView(auth, accent, error),
                AuthPhase.locked ||
                AuthPhase.unlocked => _unlockView(auth, accent, error),
              },
            ),
          ),
        ),
      ),
    );
  }

  Widget _setupView(AuthState auth, Color accent, String? error) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Icon(Icons.shield_outlined, size: 52, color: accent),
        const SizedBox(height: 16),
        const Text(
          '创建本地私密空间',
          textAlign: TextAlign.center,
          style: TextStyle(fontSize: 26, fontWeight: FontWeight.w700),
        ),
        const SizedBox(height: 10),
        const Text(
          '纯本地离线验证，无账号服务器，不自动上传数据。\n建议设置 8 位以上长口令，避免使用容易被猜测的短数字 PIN。',
          textAlign: TextAlign.center,
          style: TextStyle(color: Color(0xffa1a9b3), height: 1.6),
        ),
        const SizedBox(height: 28),
        TextField(
          key: const Key('setup_name'),
          controller: _nameCtrl,
          enabled: !auth.busy,
          decoration: const InputDecoration(
            labelText: '本地展示名称',
            border: OutlineInputBorder(),
          ),
        ),
        const SizedBox(height: 14),
        TextField(
          key: const Key('setup_password'),
          controller: _passwordCtrl,
          enabled: !auth.busy,
          obscureText: _obscure,
          decoration: InputDecoration(
            labelText: '主登录密码',
            border: const OutlineInputBorder(),
            suffixIcon: IconButton(
              onPressed: () => setState(() => _obscure = !_obscure),
              icon: Icon(
                _obscure ? Icons.visibility_outlined : Icons.visibility_off_outlined,
              ),
            ),
          ),
        ),
        const SizedBox(height: 14),
        TextField(
          key: const Key('setup_confirm'),
          controller: _confirmCtrl,
          enabled: !auth.busy,
          obscureText: _obscure,
          onSubmitted: (_) => _submitSetup(),
          decoration: const InputDecoration(
            labelText: '确认主登录密码',
            border: OutlineInputBorder(),
          ),
        ),
        const SizedBox(height: 16),
        Container(
          padding: const EdgeInsets.all(14),
          decoration: BoxDecoration(
            color: const Color(0xff171b21),
            borderRadius: BorderRadius.circular(12),
            border: Border.all(color: Colors.white12),
          ),
          child: const Text(
            '单机防丢提示：私密库数据仅保存在本机应用内部私有沙盒，其他应用与相册无法扫描，且已排除系统备份。卸载应用、清除数据、换机或遗忘密码均可能导致视频永久无法找回。',
            style: TextStyle(fontSize: 13, color: Color(0xffcfd6df), height: 1.5),
          ),
        ),
        const SizedBox(height: 8),
        CheckboxListTile(
          key: const Key('setup_risk_checkbox'),
          contentPadding: EdgeInsets.zero,
          controlAffinity: ListTileControlAffinity.leading,
          value: _acknowledgedRisk,
          onChanged: auth.busy
              ? null
              : (v) => setState(() => _acknowledgedRisk = v ?? false),
          title: const Text(
            '我已知晓单机存储与遗忘密码无法找回的风险',
            style: TextStyle(fontSize: 13),
          ),
        ),
        if (error != null) ...[
          const SizedBox(height: 8),
          Text(
            error,
            style: const TextStyle(color: Color(0xffff8a80), fontSize: 13),
          ),
        ],
        const SizedBox(height: 18),
        FilledButton(
          key: const Key('setup_submit'),
          onPressed: auth.busy ? null : _submitSetup,
          child: Text(auth.busy ? '正在生成加密配置…' : '创建并进入'),
        ),
      ],
    );
  }

  Widget _unlockView(AuthState auth, Color accent, String? error) {
    final title = auth.displayName.isEmpty ? 'Video Private' : auth.displayName;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Icon(Icons.lock_outline_rounded, size: 52, color: accent),
        const SizedBox(height: 16),
        Text(
          title,
          textAlign: TextAlign.center,
          style: const TextStyle(fontSize: 26, fontWeight: FontWeight.w700),
        ),
        const SizedBox(height: 8),
        const Text(
          '请输入本地密码解锁进入',
          textAlign: TextAlign.center,
          style: TextStyle(color: Color(0xffa1a9b3)),
        ),
        const SizedBox(height: 28),
        TextField(
          key: const Key('login_password'),
          controller: _passwordCtrl,
          enabled: !auth.busy,
          obscureText: _obscure,
          onSubmitted: (_) => _submitUnlock(),
          decoration: InputDecoration(
            labelText: '登录密码',
            border: const OutlineInputBorder(),
            suffixIcon: IconButton(
              onPressed: () => setState(() => _obscure = !_obscure),
              icon: Icon(
                _obscure ? Icons.visibility_outlined : Icons.visibility_off_outlined,
              ),
            ),
          ),
        ),
        if (error != null) ...[
          const SizedBox(height: 12),
          Text(
            error,
            style: const TextStyle(color: Color(0xffff8a80), fontSize: 13),
          ),
        ],
        const SizedBox(height: 20),
        FilledButton(
          key: const Key('login_submit'),
          onPressed: auth.busy ? null : _submitUnlock,
          child: Text(auth.busy ? '正在校验…' : '解锁进入'),
        ),
        if (auth.biometricEnabled) ...[
          const SizedBox(height: 12),
          OutlinedButton.icon(
            key: const Key('login_biometric_btn'),
            onPressed: auth.busy
                ? null
                : () {
                    setState(() => _localError = null);
                    ref.read(authProvider.notifier).unlockWithBiometric();
                  },
            icon: const Icon(Icons.fingerprint_rounded),
            label: const Text('使用指纹 / 面容解锁'),
          ),
        ],
      ],
    );
  }

  Widget _corruptedView(AuthState auth, Color accent) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        const Icon(
          Icons.warning_amber_rounded,
          size: 56,
          color: Color(0xffffb74d),
        ),
        const SizedBox(height: 16),
        const Text(
          '安全配置异常',
          textAlign: TextAlign.center,
          style: TextStyle(fontSize: 24, fontWeight: FontWeight.w700),
        ),
        const SizedBox(height: 12),
        const Text(
          '本地密码槽配置缺失或已损坏。为防止误覆盖已有私密空间目录，应用已拒绝自动重新初始化。\n\n请勿覆盖写入该目录；如为临时存储异常可尝试重新检测。',
          textAlign: TextAlign.center,
          style: TextStyle(color: Color(0xffcfd6df), height: 1.6),
        ),
        const SizedBox(height: 24),
        FilledButton(
          onPressed: auth.busy
              ? null
              : () => ref.read(authProvider.notifier).bootstrap(force: true),
          child: const Text('重新检测状态'),
        ),
      ],
    );
  }
}
