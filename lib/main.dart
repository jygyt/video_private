import 'dart:async';

import 'package:flutter/foundation.dart' show PlatformDispatcher, kDebugMode;
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:material_ui/material_ui.dart';

import 'features/auth/auth_controller.dart';
import 'features/auth/auth_gate_page.dart';
import 'features/auth/vault_service.dart';
import 'features/library/library.dart';
import 'features/library/library_page.dart';
import 'features/nas/nas_browser_page.dart';
import 'features/nas/nas_service.dart';
import 'features/player/player_page.dart';
import 'features/scanner/scanner_page.dart';
import 'features/settings/settings_page.dart';
import 'features/vault/transfer_progress.dart';

final _debugCrashNotifier = ValueNotifier<String?>(null);
final _messengerKey = GlobalKey<ScaffoldMessengerState>();

void _recordSanitizedDartError(String tag, Object error, StackTrace? stack) {
  if (!kDebugMode) return;
  final lines = (stack?.toString() ?? '')
      .split('\n')
      .take(14)
      .map((l) => l.replaceAll(RegExp(r'content://[^\s]+'), '<uri>'))
      .join('\n');
  _debugCrashNotifier.value = '[$tag] ${error.runtimeType}\n$lines';
}

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  if (kDebugMode) {
    final prevFlutter = FlutterError.onError;
    FlutterError.onError = (details) {
      _recordSanitizedDartError('FlutterError', details.exception, details.stack);
      prevFlutter?.call(details);
    };
    PlatformDispatcher.instance.onError = (error, stack) {
      _recordSanitizedDartError('DartError', error, stack);
      return false;
    };
  }
  runApp(const ProviderScope(child: VideoPrivate()));
}

class _AuthRouterRefresh extends ChangeNotifier {
  void trigger() => notifyListeners();
}

final _router = Provider((ref) {
  final refresh = _AuthRouterRefresh();
  ref.listen<AuthState>(authProvider, (prev, next) {
    if (!next.isUnlocked || prev?.sessionId != next.sessionId) {
      _messengerKey.currentState?.clearSnackBars();
    }
    refresh.trigger();
  });
  final router = GoRouter(
    initialLocation: '/auth',
    refreshListenable: refresh,
    redirect: (_, state) {
      final auth = ref.read(authProvider);
      final onAuth = state.matchedLocation == '/auth';
      if (!auth.isUnlocked) return onAuth ? null : '/auth';
      if (onAuth) return '/';
      if (state.matchedLocation == '/play' &&
          state.extra is! LocalVideo &&
          state.extra is! PlaybackRequest) {
        return '/';
      }
      if (state.matchedLocation == '/nas-browse' && state.extra is! NasServer) {
        return '/';
      }
      return null;
    },
    routes: [
      GoRoute(path: '/auth', builder: (_, _) => const AuthGatePage()),
      GoRoute(path: '/', builder: (_, _) => const LibraryPage()),
      GoRoute(path: '/scanner', builder: (_, _) => const ScannerPage()),
      GoRoute(
        path: '/folders',
        builder: (_, _) => const ScannerPage(browseFolders: true),
      ),
      GoRoute(path: '/settings', builder: (_, _) => const SettingsPage()),
      GoRoute(
        path: '/nas-browse',
        builder: (_, state) =>
            NasBrowserPage(server: state.extra! as NasServer),
      ),
      GoRoute(
        path: '/play',
        pageBuilder: (_, state) {
          final extra = state.extra;
          final child = extra is PlaybackRequest
              ? PlayerPage(
                  file: extra.initial,
                  queue: extra.queue,
                  initialIndex: extra.initialIndex,
                  resolveEntry: extra.resolveEntry,
                )
              : PlayerPage(file: extra! as LocalVideo);
          return CustomTransitionPage<void>(
            key: state.pageKey,
            transitionDuration: const Duration(milliseconds: 120),
            reverseTransitionDuration: const Duration(milliseconds: 120),
            child: child,
            transitionsBuilder: (_, animation, _, page) =>
                FadeTransition(opacity: animation, child: page),
          );
        },
      ),
    ],
  );
  ref.onDispose(() {
    router.dispose();
    refresh.dispose();
  });
  return router;
});

class VideoPrivate extends ConsumerStatefulWidget {
  const VideoPrivate({super.key});

  @override
  ConsumerState<VideoPrivate> createState() => _VideoPrivateState();
}

class _VideoPrivateState extends ConsumerState<VideoPrivate>
    with WidgetsBindingObserver {
  bool _checkingCrash = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    Future.microtask(() async {
      await ref.read(authProvider.notifier).bootstrap();
      await _checkNativeDebugCrash();
    });
  }

  Future<void> _checkNativeDebugCrash() async {
    if (!kDebugMode || _checkingCrash || !mounted) return;
    _checkingCrash = true;
    try {
      final trace = await ref.read(vaultServiceProvider).readDebugCrash();
      if (mounted && trace != null && trace.trim().isNotEmpty) {
        _debugCrashNotifier.value = trace;
      }
    } catch (_) {
      // Ignore in widget tests or non-Android hosts.
    } finally {
      _checkingCrash = false;
    }
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    unawaited(ref.read(authProvider.notifier).onLifecycleChanged(state));
    if (state == AppLifecycleState.resumed) {
      unawaited(_checkNativeDebugCrash());
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    const accent = Color(0xffa5efd7);
    final showVeil = ref.watch(authProvider.select((s) => s.privacyVeil));
    final sessionId = ref.watch(authProvider.select((s) => s.sessionId));
    return MaterialApp.router(
      title: 'Video Private',
      scaffoldMessengerKey: _messengerKey,
      debugShowCheckedModeBanner: false,
      routerConfig: ref.watch(_router),
      locale: const Locale('zh', 'CN'),
      localizationsDelegates: GlobalMaterialLocalizations.delegates,
      supportedLocales: const [Locale('zh', 'CN')],
      theme: ThemeData(
        brightness: Brightness.dark,
        colorScheme: ColorScheme.fromSeed(
          brightness: Brightness.dark,
          seedColor: accent,
          primary: accent,
          surface: const Color(0xff171b21),
        ),
        scaffoldBackgroundColor: const Color(0xff0c0e12),
        filledButtonTheme: const FilledButtonThemeData(
          style: ButtonStyle(
            minimumSize: WidgetStatePropertyAll(Size(84, 54)),
            foregroundColor: WidgetStatePropertyAll(Color(0xff09241e)),
            textStyle: WidgetStatePropertyAll(
              TextStyle(fontWeight: FontWeight.w700, fontSize: 16),
            ),
          ),
        ),
      ),
      builder: (context, child) => Stack(
        fit: StackFit.expand,
        children: [
          child ?? const SizedBox.shrink(),
          TransferOverlay(
            sessionId: sessionId,
            onLock: () => ref.read(authProvider.notifier).lockNow(),
          ),
          if (showVeil)
            const ColoredBox(
              key: Key('privacy_veil'),
              color: Color(0xff0c0e12),
              child: Center(
                child: Icon(
                  Icons.lock_outline_rounded,
                  size: 48,
                  color: Color(0xffa5efd7),
                ),
              ),
            ),
          if (kDebugMode)
            ValueListenableBuilder<String?>(
              valueListenable: _debugCrashNotifier,
              builder: (ctx, crashText, _) {
                if (crashText == null || crashText.isEmpty) {
                  return const SizedBox.shrink();
                }
                final hasCrashStack =
                    crashText.startsWith('[Debug Crash]') ||
                    crashText.startsWith('[Java/Kotlin Crash] Uncaught/');
                return ColoredBox(
                  color: Colors.black87,
                  child: Center(
                    child: ConstrainedBox(
                      constraints: const BoxConstraints(
                        maxWidth: 420,
                        maxHeight: 540,
                      ),
                      child: Material(
                        color: const Color(0xff171b21),
                        borderRadius: BorderRadius.circular(16),
                        child: Padding(
                          padding: const EdgeInsets.all(20),
                          child: Column(
                            mainAxisSize: MainAxisSize.min,
                            crossAxisAlignment: CrossAxisAlignment.stretch,
                            children: [
                              Text(
                                hasCrashStack
                                    ? '上次崩溃堆栈（Debug 已脱敏）'
                                    : '异常或中断记录（Debug 已脱敏）',
                                style: const TextStyle(
                                  fontSize: 18,
                                  fontWeight: FontWeight.w700,
                                  color: Color(0xffff8a80),
                                ),
                              ),
                              const SizedBox(height: 6),
                              const Text(
                                '不含文件名与密钥，请截图或点下方复制发给开发者定位根因。',
                                style: TextStyle(
                                  fontSize: 12,
                                  color: Color(0xffa1a9b3),
                                ),
                              ),
                              const SizedBox(height: 12),
                              Flexible(
                                child: SingleChildScrollView(
                                  child: SelectableText(
                                    crashText,
                                    style: const TextStyle(
                                      fontSize: 11,
                                      fontFamily: 'monospace',
                                      color: Colors.white,
                                    ),
                                  ),
                                ),
                              ),
                              const SizedBox(height: 14),
                              Row(
                                mainAxisAlignment: MainAxisAlignment.end,
                                children: [
                                  TextButton(
                                    onPressed: () {
                                      unawaited(
                                        Clipboard.setData(
                                          ClipboardData(text: crashText),
                                        ),
                                      );
                                    },
                                    child: Text(
                                      hasCrashStack ? '复制堆栈' : '复制记录',
                                    ),
                                  ),
                                  const SizedBox(width: 8),
                                  FilledButton(
                                    onPressed: () =>
                                        _debugCrashNotifier.value = null,
                                    child: const Text('关闭'),
                                  ),
                                ],
                              ),
                            ],
                          ),
                        ),
                      ),
                    ),
                  ),
                );
              },
            ),
        ],
      ),
    );
  }
}
