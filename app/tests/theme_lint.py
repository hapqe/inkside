#!/usr/bin/env python3
"""Theme lint: fails when UI gets a colour from anywhere but the app theme.

Every colour in the app comes from the theme in use (ThemeConfig.current(), MainActivity.M3_*,
the chat's CSS variables). This check looks through the sources for the ways a colour slips out
of it, the ones that kept turning views into system or placeholder colours after a change:

  color-literal    a hard-coded colour: 0xAARRGGBB, Color.WHITE / rgb() / parseColor(), "#RRGGBB"
                   (alpha-only values like 0x40000000, the 0x00FFFFFF mask and 0 are fine:
                   they combine with a theme colour). In the chat HTML: a colour outside the
                   fallback of a var(--…).
  system-color     a platform colour or attribute: android.R.color, ?android:attr/color…,
                   R.color.* (static resources that never follow the chosen theme),
                   @android:color/* in res/ (but transparent).
  system-theme     a platform theme for a window or dialog (Theme_DeviceDefault, Theme_Material…).
  stock-widget     a widget the app has its own version of (CLAUDE.md): Button, Switch, CheckBox,
                   RadioButton, ToggleButton, Spinner, PopupMenu, AlertDialog, Toast.
  unwatched-window a file that opens a window (setContentView, new PopupWindow) more
                   often than it hands one to ThemeGuard.watch, which keeps it in the theme.

What is there today is listed in tests/theme_lint_baseline.txt (count per rule and file); the
check fails as soon as a count goes up. A line that must keep its colour (user content: ink
palettes, page paper, file-type colours) says why with a `theme-ok: <reason>` comment. The
palettes themselves (ThemeConfig.java) are exempt.

  python3 tests/theme_lint.py             check (run by build.sh)
  python3 tests/theme_lint.py --update    rewrite the baseline after removing violations
  python3 tests/theme_lint.py --root DIR  check another tree (the self-test uses this)
"""
import os
import re
import sys

EXEMPT_FILES = {"ThemeConfig.java"}

HEX8 = re.compile(r"(?<![0-9A-Za-z_])0[xX]([0-9A-Fa-f]{8})(?![0-9A-Fa-f])(?![lL])")
COLOR_CONST = re.compile(r"\bColor\.(WHITE|BLACK|RED|GREEN|BLUE|GRAY|DKGRAY|LTGRAY|YELLOW|CYAN|MAGENTA"
                         r"|rgb|argb|parseColor|valueOf)\b")
STRING_HEX = re.compile(r"\"#(?:[0-9A-Fa-f]{3}|[0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})\"")
SYSTEM_COLOR = re.compile(r"android\.R\.color\.|android\.R\.attr\.(?:color|textColor)|"
                          r"getColor\(\s*android|getColorStateList\(\s*android|"
                          r"(?<![\w.])R\.color\.")
SYSTEM_THEME = re.compile(r"\bTheme_(?:DeviceDefault|Material|Holo)\w*")
STOCK_WIDGET = re.compile(r"new\s+(?:android\.widget\.)?(?:Button|Switch|CheckBox|RadioButton|ToggleButton"
                          r"|Spinner|PopupMenu)\s*\(|\bAlertDialog\b|\bToast\.makeText\b")
WINDOW = re.compile(r"\bsetContentView\s*\(|new\s+(?:android\.widget\.)?PopupWindow\s*\(")
WATCH = re.compile(r"\bThemeGuard\.watch\s*\(")

CSS_VAR = re.compile(r"var\(\s*--[\w-]+\s*(?:,(?:[^()]|\([^()]*\))*)?\)")
CSS_COLOR = re.compile(r"(?<![\w&])#(?:[0-9A-Fa-f]{8}|[0-9A-Fa-f]{6}|[0-9A-Fa-f]{3,4})\b|\b(?:rgba?|hsla?)\s*\(")
RES_SYSTEM_COLOR = re.compile(r"@android:color/(?!transparent\b)\w+|\?android:attr/(?:color|textColor)\w*")


def alpha_only(hexdigits):
    v = int(hexdigits, 16)
    return v == 0 or v == 0x00FFFFFF or (v & 0x00FFFFFF) == 0


def strip_java(line, state):
    """The code of one line: no comments, string contents kept (for "#RRGGBB")."""
    out = []
    i = 0
    n = len(line)
    while i < n:
        if state["block"]:
            end = line.find("*/", i)
            if end < 0:
                return "".join(out)
            state["block"] = False
            i = end + 2
            continue
        c = line[i]
        if c == '"' or c == "'":
            j = i + 1
            while j < n and line[j] != c:
                j += 2 if line[j] == "\\" else 1
            out.append(line[i:j + 1])
            i = j + 1
            continue
        if line.startswith("//", i):
            break
        if line.startswith("/*", i):
            state["block"] = True
            i += 2
            continue
        out.append(c)
        i += 1
    return "".join(out)


def scan_java(path, rel, hits):
    state = {"block": False}
    windows = []
    watches = 0
    with open(path, encoding="utf-8") as f:
        for no, raw in enumerate(f, 1):
            ok = "theme-ok" in raw
            code = strip_java(raw.rstrip("\n"), state)
            if not code.strip():
                continue
            if WATCH.search(code):
                watches += len(WATCH.findall(code))
            for _ in WINDOW.findall(code):
                windows.append((no, raw.strip()))
            if ok:
                continue
            for m in HEX8.finditer(code):
                # A ripple's mask: only its alpha counts, the colour is never seen.
                if m.group(1).upper() == "FFFFFFFF" and "mask" in code.lower():
                    continue
                if not alpha_only(m.group(1)):
                    hits.append(("color-literal", rel, no, raw.strip()))
            for _ in COLOR_CONST.finditer(code):
                hits.append(("color-literal", rel, no, raw.strip()))
            for _ in STRING_HEX.finditer(code):
                hits.append(("color-literal", rel, no, raw.strip()))
            for _ in SYSTEM_COLOR.finditer(code):
                hits.append(("system-color", rel, no, raw.strip()))
            for _ in SYSTEM_THEME.finditer(code):
                hits.append(("system-theme", rel, no, raw.strip()))
            for _ in STOCK_WIDGET.finditer(code):
                hits.append(("stock-widget", rel, no, raw.strip()))
    for no, text in windows[watches:] if len(windows) > watches else []:
        hits.append(("unwatched-window", rel, no, text))


def scan_html(path, rel, hits):
    with open(path, encoding="utf-8") as f:
        for no, raw in enumerate(f, 1):
            if "theme-ok" in raw:
                continue
            code = raw
            # Nested var() fallbacks: strip innermost first.
            prev = None
            while prev != code:
                prev = code
                code = CSS_VAR.sub("var()", code)
            for _ in CSS_COLOR.finditer(code):
                hits.append(("color-literal", rel, no, raw.strip()))


def scan_res(path, rel, hits):
    with open(path, encoding="utf-8") as f:
        for no, raw in enumerate(f, 1):
            if "theme-ok" in raw:
                continue
            for _ in RES_SYSTEM_COLOR.finditer(raw):
                hits.append(("system-color", rel, no, raw.strip()))


def scan(root):
    hits = []
    src = os.path.join(root, "src")
    for d, _, files in os.walk(src):
        for name in sorted(files):
            if name.endswith(".java") and name not in EXEMPT_FILES:
                p = os.path.join(d, name)
                scan_java(p, os.path.relpath(p, root), hits)
    assets = os.path.join(root, "assets")
    for d, _, files in os.walk(assets):
        for name in sorted(files):
            if name.endswith(".html") and ".min." not in name:
                p = os.path.join(d, name)
                scan_html(p, os.path.relpath(p, root), hits)
    res = os.path.join(root, "res")
    for d, _, files in os.walk(res):
        for name in sorted(files):
            if name.endswith(".xml"):
                p = os.path.join(d, name)
                scan_res(p, os.path.relpath(p, root), hits)
    return hits


def counts(hits):
    c = {}
    for rule, rel, _, _ in hits:
        c[(rule, rel)] = c.get((rule, rel), 0) + 1
    return c


def read_baseline(path):
    base = {}
    if not os.path.exists(path):
        return base
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            rule, rel, n = line.split("\t")
            base[(rule, rel)] = int(n)
    return base


def write_baseline(path, c):
    with open(path, "w", encoding="utf-8") as f:
        f.write("# Theme lint baseline (tests/theme_lint.py): what predates the check, per rule and file.\n"
                "# Counts may only go down. After removing violations: python3 tests/theme_lint.py --update\n")
        for (rule, rel), n in sorted(c.items()):
            f.write("%s\t%s\t%d\n" % (rule, rel, n))


def main(argv):
    here = os.path.dirname(os.path.abspath(__file__))
    root = os.path.dirname(here)
    baseline = os.path.join(here, "theme_lint_baseline.txt")
    update = "--update" in argv
    if "--root" in argv:
        root = argv[argv.index("--root") + 1]
        baseline = os.path.join(root, "theme_lint_baseline.txt")
    hits = scan(root)
    c = counts(hits)
    if update:
        write_baseline(baseline, c)
        print("theme lint: baseline written (%d entries, %d findings)" % (len(c), len(hits)))
        return 0
    base = read_baseline(baseline)
    bad = [(k, n) for k, n in sorted(c.items()) if n > base.get(k, 0)]
    if bad:
        print("theme lint: colours from outside the app theme (see tests/theme_lint.py, CLAUDE.md \"UI style\")")
        for (rule, rel), n in bad:
            allowed = base.get((rule, rel), 0)
            print("\n  %s in %s: %d, %d allowed" % (rule, rel, n, allowed))
            for r, f, no, text in hits:
                if r == rule and f == rel:
                    print("    %s:%d  %s" % (rel, no, text[:140]))
        print("\nUse the theme (ThemeConfig.current(), M3_*, ThemeGuard.bind, CSS var(--…)) and the app's"
              " own widgets;\nfor a colour that is content, not chrome, add `// theme-ok: <why>` to the line.")
        return 1
    lower = sum(1 for k, n in base.items() if c.get(k, 0) < n)
    msg = "theme lint: ok (%d known findings in the baseline)" % sum(c.values())
    if lower:
        msg += "; %d baseline entries could shrink: --update" % lower
    print(msg)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
