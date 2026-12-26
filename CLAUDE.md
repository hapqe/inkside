# Inkside: notes for agents

## UI style

Every new UI element looks like the rest of the app. Inkside has its own Material 3 look
(theme colours, pill buttons, rounded cards, its own motion, and the "sketch" look of the
Inkside themes). Stock platform widgets and plain HTML controls look cheap next to it, so
don't use them. Before adding something, find the nearest existing piece of UI and build
yours from the same parts:

- **Menus / context menus:** `M3Menu` (`add`, `addDestructive`, `divider`, `showAt` /
  `showUnder`). Don't use `PopupMenu`.
- **Dialogs:** `M3Dialog.Builder`. Don't use `AlertDialog`. Often a dialog isn't needed at
  all: edit things in place (e.g. a chat message is edited in its own bubble), or use a menu.
- **Buttons:** `MainActivity#m3Button` (text / tonal / filled, a 40dp pill). Don't use a
  bare `Button`.
- **Colours:** the theme's (`MainActivity.M3_*`, `ThemeConfig.current()`), never hard-coded,
  never the platform's (`android.R.color`, `R.color.*`, `Theme_DeviceDefault`). A component
  with its own colour fields initialises them from `ThemeConfig.current()`, not from literals.
  A view styled once and never again drifts out of the theme on a theme change: style new UI
  with `ThemeGuard.bind(view, theme -> …)` (re-run on every change) instead of adding it to
  the list in `applyAppTheme`. Every new window (activity, dialog, popup) goes through
  `ThemeGuard.watch(root)`, which paints the platform parts (cursor, handles, selection,
  spinners, scroll edges) in the theme. `tests/theme_lint.py` (run by `build.sh`, self-test
  `tests/run_theme_lint_test.sh`) fails the build on a new violation; a colour that is
  content, not chrome (ink palette, page paper), gets `// theme-ok: <why>`.
  Spacing comes from the `SPACE_*` scale.
- **Inkside themes:** `SketchStyle` (`outline`, `watch`) gives the ink border and hard
  shadow; new surfaces need it too.
- **Feedback:** `MainActivity#snackbar`, not `Toast`.
- **Chat (WebView, `app/assets/chat/index.html`):** use the CSS variables the app sets
  (`--primary`, `--primary-container`, `--on-primary-container`, `--fg`, `--muted`,
  `--outline`, …; see `ChatView.chatThemeJs`). Buttons follow the same text / filled pill
  shapes, with an `html.sketch` variant. For menus, call into the app over the JS bridge and
  open a native `M3Menu` rather than drawing an HTML one.

If no existing piece fits, build the new one in the same language: same corner radii,
type sizes, colours and motion. Then reuse it.
