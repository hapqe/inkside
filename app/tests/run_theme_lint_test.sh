#!/bin/bash
# Usage: run_theme_lint_test.sh
# The theme lint catches each way a colour slips out of the theme, lets theme colours through,
# and the app's own sources pass it.
set -euo pipefail
cd "$(dirname "$0")"
T="$(mktemp -d)"
trap 'rm -rf "$T"' EXIT
mkdir -p "$T/src/x" "$T/assets/chat" "$T/res/values"
failed=0

expect() { # expect <pass|fail> <what> <rule or ""> ; lints $T
    local want="$1" what="$2" rule="$3" out code=0
    out="$(python3 theme_lint.py --root "$T" 2>&1)" || code=$?
    if [ "$want" = pass ] && [ $code -eq 0 ]; then echo "ok   $what"
    elif [ "$want" = fail ] && [ $code -ne 0 ] && { [ -z "$rule" ] || grep -q "$rule" <<<"$out"; }; then echo "ok   $what"
    else echo "FAIL $what (exit $code)"; echo "$out" | sed 's/^/     /'; failed=1; fi
}
java() { printf '%s\n' "package x;" "class A {" "$1" "}" > "$T/src/x/A.java"; }
reset() { rm -f "$T/src/x/"*.java "$T/assets/chat/"*.html "$T/res/values/"*.xml; }

reset; java 'int c = act.M3_PRIMARY; int a = (c & 0x00FFFFFF) | 0x40000000; long h = 0x9E3779B97F4A7C15L; int z = 0x00000000;'
expect pass "theme colours, alpha and masks" ""
reset; java 'void f(GradientDrawable mask) { mask.setColor(0xFFFFFFFF); }'
expect pass "a ripple mask" ""
reset; java 'int c = 0xFF3F51B5;'
expect fail "a hex colour" color-literal
reset; java 'int c = android.graphics.Color.WHITE;'
expect fail "Color.WHITE" color-literal
reset; java 'int c = Color.parseColor("#123456");'
expect fail "parseColor and a #RRGGBB string" color-literal
reset; java 'int c = 0xFF3F51B5; // theme-ok: ink colour'
expect pass "theme-ok marks content colours" ""
reset; java '// int c = 0xFF3F51B5;  /* 0xFF000001 */'
expect pass "colours in comments" ""
reset; java 'int c = ctx.getColor(android.R.color.system_accent1_500);'
expect fail "a system colour" system-color
reset; java 'int c = ctx.getColor(R.color.accent);'
expect fail "a static colour resource" system-color
reset; java 'Dialog d = new Dialog(act, android.R.style.Theme_DeviceDefault_NoActionBar);'
expect fail "a platform theme" system-theme
reset; java 'View b = new Button(ctx);'
expect fail "a stock Button" stock-widget
reset; java 'void f() { Toast.makeText(c, "x", 0).show(); }'
expect fail "a Toast" stock-widget
reset; java 'void f() { new AlertDialog.Builder(c).show(); }'
expect fail "an AlertDialog" stock-widget
reset; java 'void f() { setContentView(root); }'
expect fail "a window not handed to ThemeGuard" unwatched-window
reset; java 'void f() { setContentView(root); ThemeGuard.watch(root); }'
expect pass "a watched window" ""
reset; java ''; printf '%s\n' '.a { color: var(--fg, #E6E1E9); background: var(--x, rgba(0,0,0,.2)); }' > "$T/assets/chat/index.html"
expect pass "CSS colours as var() fallbacks" ""
printf '%s\n' '.a { color: #E6E1E9; }' > "$T/assets/chat/index.html"
expect fail "a bare CSS colour" color-literal
reset; java ''; printf '%s\n' '<resources><style name="A"><item name="android:colorAccent">@android:color/system_accent1_500</item></style></resources>' > "$T/res/values/styles.xml"
expect fail "a system colour in res" system-color

# A baseline lets what is there stay, and fails as soon as a count goes up.
reset; java 'int c = 0xFF3F51B5;'
python3 theme_lint.py --root "$T" --update > /dev/null
expect pass "baselined finding" ""
java 'int c = 0xFF3F51B5; int d = 0xFF00FF00;'
expect fail "one more than the baseline" color-literal
rm -f "$T/theme_lint_baseline.txt"

# And the app itself.
if python3 theme_lint.py; then echo "ok   app sources"; else echo "FAIL app sources"; failed=1; fi
exit $failed
