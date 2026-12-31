import 'dart:async';

import 'package:flutter/widgets.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../library/library.dart';
import 'vault_service.dart';

enum AuthPhase { loading, uninitialized, locked, unlocked, corrupted }

class AuthState {
  const AuthState({
    required this.phase,
    this.displayName = '',
    this.autoLockSeconds = 0,
    this.sessionId,
    this.role,
    this.pendingShareCount = 0,
    this.biometricAvailable = false,
    this.biometricEnabled = false,
    this.privacyVeil = false,
    this.busy = false,
    this.errorMessage,
  });

  final AuthPhase phase;
  final String displayName;
  final int autoLockSeconds;
  final String? sessionId;
  final String? role;
  final int pendingShareCount;
  final bool biometricAvailable;
  final bool biometricEnabled;
  final bool privacyVeil;
  final bool busy;
  final String? errorMessage;

  bool get isUnlocked => phase == AuthPhase.unlocked && sessionId != null;

  AuthState copyWith({
    AuthPhase? phase,
    String? displayName,
    int? autoLockSeconds,
    String? sessionId,
    bool clearSession = false,
    String? role,
    int? pendingShareCount,
    bool? biometricAvailable,
    bool? biometricEnabled,
    bool? privacyVeil,
    bool? busy,
    String? errorMessage,
    bool clearError = false,
  }) => AuthState(
    phase: phase ?? this.phase,
    displayName: displayName ?? this.displayName,
    autoLockSeconds: autoLockSeconds ?? this.autoLockSeconds,
    sessionId: clearSession ? null : (sessionId ?? this.sessionId),
    role: clearSession ? null : (role ?? this.role),
    pendingShareCount: pendingShareCount ?? this.pendingShareCount,
    biometricAvailable: biometricAvailable ?? this.biometricAvailable,
    biometricEnabled: biometricEnabled ?? this.biometricEnabled,
    privacyVeil: privacyVeil ?? this.privacyVeil,
    busy: busy ?? this.busy,
    errorMessage: clearError ? null : (errorMessage ?? this.errorMessage),
  );
}

typedef MonotonicClock = Duration Function();

final _defaultStopwatch = Stopwatch()..start();

final monotonicClockProvider = Provider<MonotonicClock>(
  (_) =>
      () => _defaultStopwatch.elapsed,
);

final authProvider = NotifierProvider<AuthController, AuthState>(
  AuthController.new,
);

class AuthController extends Notifier<AuthState> {
  Duration? _backgroundedAt;
  Timer? _backgroundLock;
  int _lifecycleRevision = 0;
  bool _bootstrapped = false;
  final _activeSystemPickers = <Object>{};
  final _deleteConfirmation = Object();

  VaultService get _service => ref.read(vaultServiceProvider);
  MonotonicClock get _clock => ref.read(monotonicClockProvider);

  @override
  AuthState build() {
    final service = ref.read(vaultServiceProvider);
    service.setOnNativeScreenLocked(onNativeScreenLock);
    service.setOnDeleteConfirmation((sid, visible) {
      if (!ref.mounted || state.sessionId != sid || !state.isUnlocked) return;
      if (visible) {
        _activeSystemPickers.add(_deleteConfirmation);
      } else {
        _activeSystemPickers.remove(_deleteConfirmation);
      }
    });
    service.setOnPendingShares((count) {
      if (ref.mounted) state = state.copyWith(pendingShareCount: count);
    });
    ref.onDispose(() {
      _backgroundLock?.cancel();
      service.setOnNativeScreenLocked(null);
      service.setOnDeleteConfirmation(null);
      service.setOnPendingShares(null);
    });
    return const AuthState(phase: AuthPhase.loading);
  }

  Future<BiometricStatus> _readBiometricSafe() async {
    try {
      return await _service.biometricStatus();
    } catch (_) {
      return const BiometricStatus();
    }
  }

  Future<void> bootstrap({bool force = false}) async {
    if (_bootstrapped && !force) return;
    _bootstrapped = true;
    try {
      final snap = await _service.status();
      final shares = await _service.pendingShareCount();
      final bio = await _readBiometricSafe();
      if (!ref.mounted) return;
      _applySnapshot(snap, pendingShareCount: shares, biometric: bio);
    } catch (_) {
      if (!ref.mounted) return;
      state = state.copyWith(
        phase: AuthPhase.corrupted,
        clearSession: true,
        busy: false,
        errorMessage: '无法读取本地安全状态，请重试。',
      );
    }
  }

  Future<bool> setup({
    required String displayName,
    required String password,
  }) async {
    if (state.busy) return false;
    state = state.copyWith(busy: true, clearError: true);
    try {
      final snap = await _service.setup(
        displayName: displayName,
        password: password,
      );
      if (!ref.mounted) return false;
      _backgroundedAt = null;
      _applySnapshot(snap);
      return state.isUnlocked;
    } on VaultException catch (e) {
      if (!ref.mounted) return false;
      state = state.copyWith(
        busy: false,
        errorMessage: e.code == 'invalid_state'
            ? '检测到已有本地空间，禁止覆盖初始化。'
            : '创建空间失败，请检查密码输入后重试。',
      );
      return false;
    } catch (_) {
      if (!ref.mounted) return false;
      state = state.copyWith(busy: false, errorMessage: '创建空间失败，请重试。');
      return false;
    }
  }

  Future<bool> unlock(String password) async {
    if (state.busy) return false;
    state = state.copyWith(busy: true, clearError: true);
    try {
      final res = await _service.unlock(password);
      if (!ref.mounted) return false;
      _backgroundedAt = null;
      switch (res.outcome) {
        case VaultUnlockResult.success:
          final shares = await _service.pendingShareCount();
          final bio = await _readBiometricSafe();
          if (!ref.mounted) return false;
          _applySnapshot(res.snapshot, pendingShareCount: shares, biometric: bio);
          return true;
        case VaultUnlockResult.invalid:
          state = state.copyWith(
            phase: AuthPhase.locked,
            clearSession: true,
            busy: false,
            errorMessage: '密码不正确，请稍后重试。',
          );
          return false;
        case VaultUnlockResult.uninitialized:
          _applySnapshot(res.snapshot);
          return false;
        case VaultUnlockResult.corrupted:
          state = state.copyWith(
            phase: AuthPhase.corrupted,
            clearSession: true,
            busy: false,
            errorMessage: '安全配置异常，已拒绝挂载以防损坏数据。',
          );
          return false;
      }
    } catch (_) {
      if (!ref.mounted) return false;
      state = state.copyWith(busy: false, errorMessage: '解锁失败，请重试。');
      return false;
    }
  }

  Future<bool> unlockWithBiometric() async {
    if (state.busy || !state.biometricEnabled) return false;
    state = state.copyWith(busy: true, clearError: true);
    try {
      final snap = await _service.unlockWithBiometric();
      final shares = await _service.pendingShareCount();
      final bio = await _readBiometricSafe();
      if (!ref.mounted) return false;
      _backgroundedAt = null;
      _applySnapshot(snap, pendingShareCount: shares, biometric: bio);
      return state.isUnlocked;
    } on VaultException catch (e) {
      if (!ref.mounted) return false;
      if (e.code == 'biometric_invalidated' || e.code == 'biometric_disabled') {
        state = state.copyWith(
          busy: false,
          biometricEnabled: false,
          errorMessage: '检测到系统生物特征或密钥变化，已自动停用快捷解锁，请改用密码登录。',
        );
      } else if (e.code == 'biometric_cancelled') {
        state = state.copyWith(busy: false, clearError: true);
      } else {
        state = state.copyWith(
          busy: false,
          errorMessage: '生物识别验证未通过，请改用密码登录。',
        );
      }
      return false;
    } catch (_) {
      if (!ref.mounted) return false;
      state = state.copyWith(busy: false, errorMessage: '生物识别解锁失败，请改用密码登录。');
      return false;
    }
  }

  Future<String?> setBiometricEnabled(bool enable) async {
    final sid = state.sessionId;
    if (!state.isUnlocked || sid == null) {
      await lockNow();
      return '会话已锁定，请重新登录。';
    }
    try {
      if (enable) {
        await runWithSystemPicker(() => _service.enableBiometric(sid));
      } else {
        await _service.disableBiometric(sid);
      }
      final bio = await _readBiometricSafe();
      if (!ref.mounted) return null;
      state = state.copyWith(
        biometricAvailable: bio.available,
        biometricEnabled: bio.enabled,
      );
      return null;
    } on VaultException catch (e) {
      if (!ref.mounted) return null;
      if (e.code == 'locked') {
        await lockNow();
        return '会话已过期，请重新登录。';
      }
      if (e.code == 'biometric_cancelled') return null;
      return '设置生物识别快捷解锁失败，请确认手机已录入强生物特征。';
    } catch (_) {
      return '设置生物识别快捷解锁失败，请重试。';
    }
  }

  Future<String?> changePassword({
    required String currentPassword,
    required String newPassword,
  }) async {
    final sid = state.sessionId;
    if (!state.isUnlocked || sid == null) {
      await lockNow();
      return '会话已锁定，请重新登录。';
    }
    try {
      final snap = await _service.changePassword(
        sessionId: sid,
        currentPassword: currentPassword,
        newPassword: newPassword,
      );
      final bio = await _readBiometricSafe();
      if (!ref.mounted) return null;
      _applySnapshot(snap, biometric: bio);
      return null;
    } on VaultException catch (e) {
      if (!ref.mounted) return '修改失败';
      switch (e.code) {
        case 'invalid_password':
          return '当前密码不正确。';
        case 'invalid_argument':
          return '新密码不合法或与其他空间冲突。';
        case 'locked':
          await lockNow();
          return '会话已过期，请重新登录。';
        default:
          return '密码更新失败，原密码仍有效。';
      }
    } catch (_) {
      return '密码更新失败，原密码仍有效。';
    }
  }

  Future<bool> setAutoLockSeconds(int seconds) async {
    final sid = state.sessionId;
    if (!state.isUnlocked || sid == null) {
      await lockNow();
      return false;
    }
    try {
      final snap = await _service.setAutoLockSeconds(
        sessionId: sid,
        seconds: seconds,
      );
      if (!ref.mounted) return false;
      _applySnapshot(snap);
      return true;
    } on VaultException catch (e) {
      if (e.code == 'locked') await lockNow();
      return false;
    } catch (_) {
      return false;
    }
  }

  Future<String?> configureDecoyPassword({
    required String realPassword,
    required String decoyPassword,
  }) async {
    final sid = state.sessionId;
    if (!state.isUnlocked || sid == null || state.role != 'real') {
      return '仅主空间可管理此项。';
    }
    try {
      final snap = await _service.configureDecoyPassword(
        sessionId: sid,
        realPassword: realPassword,
        decoyPassword: decoyPassword,
      );
      final bio = await _readBiometricSafe();
      if (!ref.mounted) return null;
      _applySnapshot(snap, biometric: bio);
      return null;
    } on VaultException catch (e) {
      return switch (e.code) {
        'invalid_password' => '主登录密码不正确。',
        'invalid_argument' => '伪装密码不能与主密码相同或为空。',
        'locked' => '会话已锁定，请重新登录。',
        _ => '设置伪装空间密码失败，请重试。',
      };
    } catch (_) {
      return '设置伪装空间密码失败，请重试。';
    }
  }

  Future<String?> disableDecoySpace({required String realPassword}) async {
    final sid = state.sessionId;
    if (!state.isUnlocked || sid == null || state.role != 'real') {
      return '仅主空间可管理此项。';
    }
    try {
      final snap = await _service.disableDecoySpace(
        sessionId: sid,
        realPassword: realPassword,
      );
      final bio = await _readBiometricSafe();
      if (!ref.mounted) return null;
      _applySnapshot(snap, biometric: bio);
      return null;
    } on VaultException catch (e) {
      return switch (e.code) {
        'invalid_password' => '主登录密码不正确。',
        'locked' => '会话已锁定，请重新登录。',
        _ => '停用伪装空间失败，请重试。',
      };
    } catch (_) {
      return '停用伪装空间失败，请重试。';
    }
  }

  Future<void> dismissPendingShares() async {
    await _service.dismissPendingShares();
    if (ref.mounted) state = state.copyWith(pendingShareCount: 0);
  }

  Future<ShareImportSummary?> importPendingShares() async {
    final sid = state.sessionId;
    if (!state.isUnlocked || sid == null) return null;
    final summary = await _service.importPendingShares(sid);
    if (!ref.mounted || state.sessionId != sid) return null;
    state = state.copyWith(pendingShareCount: 0);
    return summary;
  }

  Future<void> lockNow({bool keepVeil = false}) async {
    _backgroundLock?.cancel();
    _backgroundLock = null;
    _backgroundedAt = null;
    _activeSystemPickers.clear();
    if (ref.mounted) {
      final nextPhase = switch (state.phase) {
        AuthPhase.uninitialized => AuthPhase.uninitialized,
        AuthPhase.corrupted => AuthPhase.corrupted,
        _ => AuthPhase.locked,
      };
      state = state.copyWith(
        phase: nextPhase,
        clearSession: true,
        privacyVeil: keepVeil,
        busy: false,
        clearError: true,
      );
      ref.read(libraryProvider.notifier).clear();
    }
    try {
      final snap = await _service.lock();
      final bio = await _readBiometricSafe();
      if (!ref.mounted) return;
      _applySnapshot(snap, keepVeil: keepVeil, biometric: bio);
    } catch (_) {
      // Session is already invalidated in Flutter state.
    }
  }

  void onNativeScreenLock() {
    if (!ref.mounted) return;
    unawaited(lockNow(keepVeil: false));
  }

  /// Temporarily suspends background auto-lock while an explicit user-triggered
  /// system file picker (ACTION_OPEN_DOCUMENT / ACTION_CREATE_DOCUMENT) is open.
  /// Privacy veil remains active and system screen-off still locks immediately.
  Future<T> runWithSystemPicker<T>(Future<T> Function() action) async {
    final request = Object();
    _activeSystemPickers.add(request);
    try {
      return await action();
    } finally {
      _activeSystemPickers.remove(request);
    }
  }

  Future<void> onLifecycleChanged(AppLifecycleState lifecycle) async {
    if (!ref.mounted) return;
    final revision = ++_lifecycleRevision;
    final inSystemPicker = _activeSystemPickers.isNotEmpty;
    switch (lifecycle) {
      case AppLifecycleState.inactive:
        if (state.isUnlocked) {
          if (!inSystemPicker) _backgroundedAt ??= _clock();
          state = state.copyWith(privacyVeil: true);
        }
      case AppLifecycleState.hidden:
      case AppLifecycleState.paused:
        if (state.isUnlocked) {
          state = state.copyWith(privacyVeil: true);
          if (!inSystemPicker) {
            final start = _backgroundedAt ??= _clock();
            final remaining =
                Duration(seconds: state.autoLockSeconds) - (_clock() - start);
            if (remaining <= Duration.zero) {
              await lockNow(keepVeil: true);
            } else {
              final sid = state.sessionId;
              _backgroundLock ??= Timer(remaining, () {
                _backgroundLock = null;
                if (ref.mounted && state.sessionId == sid && state.isUnlocked) {
                  unawaited(lockNow(keepVeil: true));
                }
              });
            }
          }
        }
      case AppLifecycleState.detached:
        if (state.isUnlocked) {
          await lockNow(keepVeil: true);
        }
      case AppLifecycleState.resumed:
        _backgroundLock?.cancel();
        _backgroundLock = null;
        // The native call can keep copying long after the picker has closed.
        // Only the trip to the picker is exempt from background auto-lock.
        _activeSystemPickers.clear();
        if (state.isUnlocked) {
          final awaySince = _backgroundedAt;
          _backgroundedAt = null;
          final grace = Duration(seconds: state.autoLockSeconds);
          final expired =
              !inSystemPicker &&
              awaySince != null &&
              (_clock() - awaySince) >= grace;
          if (expired) {
            await lockNow(keepVeil: false);
            return;
          }
          final sid = state.sessionId;
          final stillValid = sid != null && await _service.verifySession(sid);
          if (!ref.mounted ||
              revision != _lifecycleRevision ||
              state.sessionId != sid) {
            return;
          }
          if (!stillValid) {
            await lockNow(keepVeil: false);
            return;
          }
          state = state.copyWith(privacyVeil: false);
        } else if (state.privacyVeil) {
          state = state.copyWith(privacyVeil: false);
        }
    }
  }

  void _applySnapshot(
    VaultSnapshot snap, {
    bool? keepVeil,
    int? pendingShareCount,
    BiometricStatus? biometric,
  }) {
    final phase = switch (snap.storeStatus) {
      VaultStoreStatus.uninitialized => AuthPhase.uninitialized,
      VaultStoreStatus.corrupted => AuthPhase.corrupted,
      VaultStoreStatus.ready =>
        (!snap.locked && snap.sessionId != null)
            ? AuthPhase.unlocked
            : AuthPhase.locked,
    };
    state = state.copyWith(
      phase: phase,
      displayName: snap.displayName,
      autoLockSeconds: snap.autoLockSeconds,
      sessionId: phase == AuthPhase.unlocked ? snap.sessionId : null,
      clearSession: phase != AuthPhase.unlocked,
      role: phase == AuthPhase.unlocked ? snap.role : null,
      pendingShareCount: pendingShareCount ?? state.pendingShareCount,
      biometricAvailable: biometric?.available ?? state.biometricAvailable,
      biometricEnabled: biometric?.enabled ?? state.biometricEnabled,
      privacyVeil: keepVeil ?? state.privacyVeil,
      busy: false,
      clearError: true,
    );
  }
}
