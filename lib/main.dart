import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:material_ui/material_ui.dart';

import 'features/library/library.dart';
import 'features/library/library_page.dart';
import 'features/player/player_page.dart';

void main() => runApp(const ProviderScope(child: VideoPrivate()));

final _router = Provider((ref) {
  final router = GoRouter(
    routes: [
      GoRoute(path: '/', builder: (_, _) => const LibraryPage()),
      GoRoute(
        path: '/play',
        redirect: (_, state) => state.extra is LocalVideo ? null : '/',
        builder: (_, state) => PlayerPage(file: state.extra! as LocalVideo),
      ),
    ],
  );
  ref.onDispose(router.dispose);
  return router;
});

class VideoPrivate extends ConsumerWidget {
  const VideoPrivate({super.key});
  @override
  Widget build(BuildContext context, WidgetRef ref) {
    const accent = Color(0xffa5efd7);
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
    );
  }
}
