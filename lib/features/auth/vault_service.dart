import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

enum VaultStoreStatus { uninitialized, ready, corrupted }

enum VaultUnlockResult { success, invalid, uninitialized, corrupted }

class VaultException implements Exception {
  const VaultException(this.code);
  final String code;

  @override
  String toString() => 'VaultException($code)';
}

class VaultSnapshot {
  const VaultSnapshot({
    required this.storeStatus,
    required this.displayName,
    required this.autoLockSeconds,
    required this.locked,
    required this.sessionId,
    required this.role,
  });

  final VaultStoreStatus storeStatus;
  final String displayName;
  final int autoLockSeconds;
  final bool locked;
  final String? sessionId;
  final String? role;

  factory VaultSnapshot.fromMap(Map<Object?, Object?> map) {
    final rawStatus = map['status'] as String?;
    final storeStatus = switch (rawStatus) {
      'uninitialized' => VaultStoreStatus.uninitialized,
      'ready' => VaultStoreStatus.ready,
      _ => VaultStoreStatus.corrupted,
    };
    return VaultSnapshot(
      storeStatus: storeStatus,
      displayName: (map['displayName'] as String?) ?? '',
      autoLockSeconds: (map['autoLockSeconds'] as num?)?.toInt() ?? 0,
      locked: (map['locked'] as bool?) ?? true,
      sessionId: map['sessionId'] as String?,
      role: map['role'] as String?,
    );
  }
}

class VaultUnlockResponse {
  const VaultUnlockResponse(this.outcome, this.snapshot);
  final VaultUnlockResult outcome;
  final VaultSnapshot snapshot;
}

abstract class VaultService {
  void setOnNativeScreenLocked(void Function()? handler);
  Future<VaultSnapshot> status();
  Future<VaultSnapshot> setup({
    required String displayName,
    required String password,
  });
  Future<VaultUnlockResponse> unlock(String password);
  Future<VaultSnapshot> changePassword({
    required String sessionId,
    required String currentPassword,
    required String newPassword,
  });
  Future<VaultSnapshot> setAutoLockSeconds({
    required String sessionId,
    required int seconds,
  });
  Future<VaultSnapshot> lock();
  Future<bool> verifySession(String sessionId);
}

class MethodChannelVaultService implements VaultService {
  static const _channel = MethodChannel('vp/vault');
  static const _events = MethodChannel('vp/vault_events');

  @override
  void setOnNativeScreenLocked(void Function()? handler) {
    if (handler == null) {
      _events.setMethodCallHandler(null);
      return;
    }
    _events.setMethodCallHandler((call) async {
      if (call.method == 'screen_locked') handler();
    });
  }

  Future<T> _call<T>(String method, [Object? args]) async {
    try {
      return await _channel.invokeMethod<T>(method, args) as T;
    } on PlatformException catch (e) {
      throw VaultException(e.code);
    }
  }

  @override
  Future<VaultSnapshot> status() async {
    final map = await _call<Map<Object?, Object?>>('status');
    return VaultSnapshot.fromMap(map);
  }

  @override
  Future<VaultSnapshot> setup({
    required String displayName,
    required String password,
  }) async {
    final map = await _call<Map<Object?, Object?>>('setup', {
      'displayName': displayName,
      'password': password,
    });
    return VaultSnapshot.fromMap(map);
  }

  @override
  Future<VaultUnlockResponse> unlock(String password) async {
    final map = await _call<Map<Object?, Object?>>('unlock', {
      'password': password,
    });
    final outcome = switch (map['outcome'] as String?) {
      'success' => VaultUnlockResult.success,
      'invalid' => VaultUnlockResult.invalid,
      'uninitialized' => VaultUnlockResult.uninitialized,
      _ => VaultUnlockResult.corrupted,
    };
    final snapshot = VaultSnapshot.fromMap(
      map['snapshot'] as Map<Object?, Object?>,
    );
    return VaultUnlockResponse(outcome, snapshot);
  }

  @override
  Future<VaultSnapshot> changePassword({
    required String sessionId,
    required String currentPassword,
    required String newPassword,
  }) async {
    final map = await _call<Map<Object?, Object?>>('changePassword', {
      'sessionId': sessionId,
      'currentPassword': currentPassword,
      'newPassword': newPassword,
    });
    return VaultSnapshot.fromMap(map);
  }

  @override
  Future<VaultSnapshot> setAutoLockSeconds({
    required String sessionId,
    required int seconds,
  }) async {
    final map = await _call<Map<Object?, Object?>>('setAutoLockSeconds', {
      'sessionId': sessionId,
      'seconds': seconds,
    });
    return VaultSnapshot.fromMap(map);
  }

  @override
  Future<VaultSnapshot> lock() async {
    final map = await _call<Map<Object?, Object?>>('lock');
    return VaultSnapshot.fromMap(map);
  }

  @override
  Future<bool> verifySession(String sessionId) async {
    return _call<bool>('verifySession', {'sessionId': sessionId});
  }
}

final vaultServiceProvider = Provider<VaultService>(
  (_) => MethodChannelVaultService(),
);
