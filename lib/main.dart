import 'dart:async';

import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:material_ui/material_ui.dart';

import 'features/auth/auth_controller.dart';
import 'features/auth/auth_gate_page.dart';
import 'features/library/library.dart';
import 'features/library/library_page.dart';
import 'features/player/player_page.dart';
import 'features/scanner/scanner_page.dart';
import 'features/settings/settings_page.dart';

void main() => runApp(const ProviderScope(child: VideoPrivate()));

class _AuthRouterRefresh extends ChangeNotifier {
  void trigger() => notifyListeners();
}

final _router = Provider((ref) {
  final refresh = _AuthRouterRefresh();
  ref.listen<AuthState>(authProvider, (_, _) => refresh.trigger());
  final router = GoRouter(
    initialLocation: '/auth',
    refreshListenable: refresh,
    redirect: (_, state) {
      final auth = ref.read(authProvider);
      final onAuth = state.matchedLocation == '/auth';
      if (!auth.isUnlocked) return onAuth ? null : '/auth';
      if (onAuth) return '/';
      if (state.matchedLocation == '/play' && state.extra is! LocalVideo) {
        return '/';
      }
      return null;
    },
    routes: [
      GoRoute(path: '/auth', builder: (_, _) => const AuthGatePage()),
      GoRoute(path: '/', builder: (_, _) => const LibraryPage()),
      GoRoute(path: '/scanner', builder: (_, _) => const ScannerPage()),
      GoRoute(path: '/settings', builder: (_, _) => const SettingsPage()),
      GoRoute(
        path: '/play',
        builder: (_, state) => PlayerPage(file: state.extra! as LocalVideo),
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
  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    Future.microtask(() => ref.read(authProvider.notifier).bootstrap());
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    unawaited(ref.read(authProvider.notifier).onLifecycleChanged(state));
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
    return MaterialApp.router(
      title: 'Video Private',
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
        ],
      ),
    );
  }
}
