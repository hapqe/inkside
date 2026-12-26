/*
 * Inkside artifact kit — injected into every artifact page, ahead of the page's own scripts.
 *
 * A visualization supplies only structure: the data, the functions, the controls. Drawing,
 * axes, colours, type, spacing and the light/dark theme of the app are done here, so a
 * page never styles anything and always matches the notebook it sits in.
 *
 *   Ink.plot(target, spec)            → { update(partialSpec), destroy() }      a 2D graph
 *   Ink.plot3d(target, spec)          → { update(partialSpec), destroy() }      a 3D graph
 *   Ink.sliders(target, controls, cb) → { values, set(id, value) }
 *   Ink.colors()                      → { fg, muted, accent, surface, outline, grid, series: [...] }
 *   Ink.ramp(t)                       → the sequential colour at t in [0, 1] (light → dark)
 *   Ink.onTheme(cb)                   → cb(colors) now and whenever the theme changes
 *   Ink.math(element)                 → typeset $…$ in an element built after load
 *
 * plot spec:
 *   x: { label, min, max }            y: { label, min, max }     (min/max optional: fitted)
 *   series: [{ name, fn: x => y, domain: [a, b], n: 400 }                 a curve of a function
 *            { name, x: [...], y: [...], points: true, line: false }       data (line, points or both)
 *            { name, x: [...], y: [...], area: true }                      filled under the line
 *            { name, bars: [...], labels: [...] }                          bars
 *   marks: [{ x, y, label }]          points of interest, labelled
 *   vlines: [{ x, label, dashed }]    hlines: [{ y, label, dashed }]
 *   legend: true | false              aspect: height / width (default 0.62)
 *
 * plot3d spec:
 *   fn: (x, y) => z                   a surface over x × y           (or surface: { x: [...], y: [...], z: [[...]] })
 *   x, y, z: { label, min, max }      (z fitted when not given)
 *   curves: [{ name, fn: t => [x, y, z], domain: [a, b] }]   points: [{ x, y, z, label }]
 *   n: grid size (default 36)         aspect: height / width (default 0.8)
 *   view: { azimuth, elevation } in radians
 *
 * controls: [{ id, label, min, max, step, value }]  (label may hold $maths$)
 *           [{ id, label, type: "toggle", value: false }]
 *           [{ id, label, type: "select", options: ["a", "b"], value: "a" }]
 *   Opened as a file in the app the controls are drawn natively (its own slider, switch and
 *   dropdown); the page only hears the values. In the chat and in a browser they are drawn here,
 *   under the figure, in the app's shapes, and scroll with it like any other part of a reply.
 *   In the chat a dropdown opens the app's own menu.
 *
 * Touch: in the app (chat or file) one finger on a figure is the figure's at once: it turns a
 * 3D one, scrubs a 2D one. Two fingers scroll past it; spread or pinched they zoom a 2D graph
 * (a double tap puts it back). In a plain browser a vertical swipe scrolls past it and a
 * sideways one turns or scrubs.
 *
 * Elements and their handles (the chat's Debate mode drives a figure only through these):
 *   every element has an id: series, marks, vlines, hlines, 3D curves and points take `id`
 *   (else one is made from the name: "Ellipse" → "ellipse", or kind + number); a 3D surface is
 *   `id` of the spec ("surface" if none). Controls are their own ids.
 *   role: 1…4         the element's colour role (the theme's four series colours), optional
 *   label: "r"        a short name drawn at the element (its end; labelAt: "middle" for a
 *                     segment such as a radius), so it is not told by colour alone
 *   legend: false     no legend entry;  group: "Gitter"   elements sharing one legend entry
 *   { type: "grid", lines: 7, range: [-1, 1], map: (x, y) => [x', y'], t: 0…1 }   one element:
 *                     a grid (or what a map makes of it) moved from p to (1 - t)·p + t·map(p)
 *   3D curves may be { lines: [[[x, y, z], …], …] } (many polylines, one element).
 *   At most 24 elements per figure and 2000 points per element: more is cut, not drawn.
 *   Commands (Ink.command): set (a slider, eased), highlight, role, show, hide.
 */
(function (root) {
  "use strict";

  var SVG_NS = "http://www.w3.org/2000/svg";
  var FONT = 'ui-sans-serif, system-ui, -apple-system, "Segoe UI", Roboto, sans-serif';

  // ---- Page ---------------------------------------------------------------------------

  // A page written without a viewport would be laid out 980px wide and shrunk: give it one.
  try {
    if (typeof document !== "undefined" && !document.querySelector('meta[name="viewport"]')) {
      var vp = document.createElement("meta");
      vp.name = "viewport";
      vp.content = "width=device-width, initial-scale=1";
      (document.head || document.documentElement).appendChild(vp);
    }
  } catch (e) { /* not a browser */ }

  // ---- The app ------------------------------------------------------------------------

  /**
   * Where the page lives: "app" (opened as a file, the app's InkNative bridge is here),
   * "frame" (inside the app's chat, which asks with ?chat=1; ?native=1 from older builds),
   * or null (a plain browser: everything is drawn here).
   */
  var HOST = (function () {
    try { if (root.InkNative && typeof root.InkNative.post === "function") return "app"; } catch (e) { /* none */ }
    try {
      if (root.parent && root.parent !== root && /[?&](chat|native)=1(&|$)/.test(root.location.search)) return "frame";
    } catch (e) { /* none */ }
    return null;
  })();

  function hostSend(msg) {
    try {
      if (HOST === "app") root.InkNative.post(JSON.stringify(msg));
      else if (HOST === "frame") root.parent.postMessage({ inkside: msg }, "*");
    } catch (e) { /* the app went away */ }
  }

  var receivers = [];
  function onHost(cb) { receivers.push(cb); }
  /** The app calls this (evaluateJavascript); the chat posts the same messages. */
  function receive(msg) {
    if (typeof msg === "string") { try { msg = JSON.parse(msg); } catch (e) { return; } }
    if (!msg || typeof msg !== "object") return;
    receivers.forEach(function (cb) { try { cb(msg); } catch (e) { /* a page's own error */ } });
  }
  try {
    root.addEventListener("message", function (e) {
      if (e && e.data && e.data.inkside && e.source === root.parent) receive(e.data.inkside);
    });
  } catch (e) { /* no window */ }

  // In a chat (any frame, the floating chat's too) the figure sits on the chat's own background,
  // not on a page of its own. Transparent alone is not enough: a frame whose color-scheme differs
  // from its parent's gets an opaque backdrop from the browser (the darker box around a figure on
  // a dark theme), and the chat page declares none. So the frame declares none either; the
  // figure's colours all come from the --art-* variables, not from the scheme.
  var FRAMED = false;
  try { FRAMED = !!(root.parent && root.parent !== root); } catch (e) { FRAMED = true; }
  if (FRAMED) {
    try {
      var clear = document.createElement("style");
      clear.textContent = "html, body { background: transparent !important; }"
        + " :root { color-scheme: normal !important; }";
      (document.head || document.documentElement).appendChild(clear);
    } catch (e) { /* no DOM */ }
  }
  // In the chat the figure is as tall as it is: the chat sizes its frame from this.
  if (HOST === "frame") {
    var lastH = 0;
    var report = function () {
      var b = document.body;
      if (!b) return;
      var h = Math.ceil(Math.max(b.scrollHeight, b.getBoundingClientRect().height));
      if (Math.abs(h - lastH) < 2) return;
      lastH = h;
      hostSend({ type: "height", h: h });
    };
    var watchHeight = function () {
      report();
      if (typeof ResizeObserver === "function" && document.body) new ResizeObserver(report).observe(document.body);
      setTimeout(report, 300);
      setTimeout(report, 1200);
    };
    if (document.readyState === "loading") document.addEventListener("DOMContentLoaded", watchHeight);
    else watchHeight();
    root.addEventListener("load", report);
  }

  // ---- Theme ------------------------------------------------------------------------

  var FALLBACK = {
    bg: "#FFFEF8", surface: "#FFFFFF", fg: "#1B1B1F", muted: "#5F5E66", accent: "#3F5AA6",
    outline: "#D9D5CC", grid: "#E6E3DB", series: ["#1F6F7A", "#C0492C", "#7A5AA6", "#8A5300"],
  };

  function cssVar(name, fallback) {
    try {
      var v = getComputedStyle(document.documentElement).getPropertyValue(name).trim();
      return v || fallback;
    } catch (e) {
      return fallback;
    }
  }

  function colors() {
    var s1 = cssVar("--art-series-1", FALLBACK.series[0]);
    var s2 = cssVar("--art-series-2", FALLBACK.series[1]);
    var s3 = cssVar("--art-series-3", FALLBACK.series[2]);
    var s4 = cssVar("--art-warn", FALLBACK.series[3]);
    var c = {
      bg: cssVar("--art-bg", FALLBACK.bg),
      surface: cssVar("--art-surface", FALLBACK.surface),
      fg: cssVar("--art-fg", FALLBACK.fg),
      muted: cssVar("--art-muted", FALLBACK.muted),
      accent: cssVar("--art-accent", FALLBACK.accent),
      outline: cssVar("--art-outline", FALLBACK.outline),
      grid: cssVar("--art-grid", FALLBACK.grid),
      series: [s1, s2, s3, s4],
    };
    c.dark = lum(c.bg) < 0.4;
    return c;
  }

  // Colour maths in OKLab, so a ramp steps evenly to the eye.
  function hexRgb(hex) {
    var m = /^#?([0-9a-f]{6})/i.exec(String(hex || "").trim());
    if (!m) return [0.5, 0.5, 0.5];
    var n = parseInt(m[1], 16);
    return [(n >> 16) / 255, ((n >> 8) & 255) / 255, (n & 255) / 255];
  }
  function lin(v) { return v <= 0.04045 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4); }
  function unlin(v) { return v <= 0.0031308 ? 12.92 * v : 1.055 * Math.pow(v, 1 / 2.4) - 0.055; }
  function lum(hex) { var c = hexRgb(hex); return 0.2126 * lin(c[0]) + 0.7152 * lin(c[1]) + 0.0722 * lin(c[2]); }
  function toLab(hex) {
    var c = hexRgb(hex).map(lin);
    var l = Math.cbrt(0.4122214708 * c[0] + 0.5363325363 * c[1] + 0.0514459929 * c[2]);
    var m = Math.cbrt(0.2119034982 * c[0] + 0.6806995451 * c[1] + 0.1073969566 * c[2]);
    var s = Math.cbrt(0.0883024619 * c[0] + 0.2817188376 * c[1] + 0.6299787005 * c[2]);
    return [0.2104542553 * l + 0.793617785 * m - 0.0040720468 * s,
      1.9779984951 * l - 2.428592205 * m + 0.4505937099 * s,
      0.0259040371 * l + 0.7827717662 * m - 0.808675766 * s];
  }
  function fromLab(L) {
    var l = Math.pow(L[0] + 0.3963377774 * L[1] + 0.2158037573 * L[2], 3);
    var m = Math.pow(L[0] - 0.1055613458 * L[1] - 0.0638541728 * L[2], 3);
    var s = Math.pow(L[0] - 0.0894841775 * L[1] - 1.291485548 * L[2], 3);
    var rgb = [4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s,
      -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s,
      -0.0041960863 * l - 0.7034186147 * m + 1.707614701 * s];
    return rgb.map(function (v) { return Math.max(0, Math.min(1, unlin(v))); });
  }
  function rgbCss(rgb, a) {
    var r = Math.round(rgb[0] * 255), g = Math.round(rgb[1] * 255), b = Math.round(rgb[2] * 255);
    return a == null ? "rgb(" + r + "," + g + "," + b + ")" : "rgba(" + r + "," + g + "," + b + "," + a + ")";
  }

  /**
   * The sequential ramp of the theme: one hue (the accent), from a pale tint to a deep shade
   * in light mode; in dark mode from a deep shade up to a bright tint (dark stays the "low").
   * Returns a function t → [L, a, b].
   */
  function rampOf(c) {
    var acc = toLab(c.accent);
    var chroma = Math.hypot(acc[1], acc[2]);
    var hue = Math.atan2(acc[2], acc[1]);
    // A grey accent still gets a hue to step through.
    if (chroma < 0.04) { hue = -1.9; chroma = 0.1; }
    var C = Math.max(0.09, Math.min(0.16, chroma));
    var lo = c.dark ? 0.34 : 0.93, hi = c.dark ? 0.9 : 0.36;
    return function (t) {
      t = Math.max(0, Math.min(1, t));
      var L = lo + (hi - lo) * t;
      // Chroma peaks in the middle of the ramp, like any good sequential scale.
      var ch = C * (0.35 + 0.65 * Math.sin(Math.PI * (0.15 + 0.7 * t)));
      return [L, ch * Math.cos(hue), ch * Math.sin(hue)];
    };
  }
  function ramp(t) { return rgbCss(fromLab(rampOf(colors())(t))); }

  var themeListeners = [];
  function onTheme(cb) {
    themeListeners.push(cb);
    try { cb(colors()); } catch (e) { /* a listener's own error stays its own */ }
  }
  function themeChanged() {
    var c = colors();
    themeListeners.forEach(function (cb) { try { cb(c); } catch (e) { /* ignore */ } });
  }
  try {
    var mq = window.matchMedia("(prefers-color-scheme: dark)");
    if (mq.addEventListener) mq.addEventListener("change", themeChanged);
  } catch (e) { /* no media queries: the theme is fixed */ }

  // ---- Numbers ----------------------------------------------------------------------

  /** Round-number tick positions covering [lo, hi], about `count` of them. */
  function niceTicks(lo, hi, count) {
    if (!(isFinite(lo) && isFinite(hi))) return [0, 1];
    if (hi === lo) { hi = lo + 1; lo = lo - 1; }
    var span = hi - lo;
    var raw = span / Math.max(2, count || 5);
    var mag = Math.pow(10, Math.floor(Math.log10(raw)));
    var norm = raw / mag;
    var step = (norm < 1.5 ? 1 : norm < 3.5 ? 2 : norm < 7.5 ? 5 : 10) * mag;
    var first = Math.ceil(lo / step - 1e-9) * step;
    var out = [];
    for (var v = first, i = 0; v <= hi + step * 1e-9 && i < 60; v += step, i++) {
      out.push(Math.abs(v) < step * 1e-9 ? 0 : +v.toPrecision(12));
    }
    return out;
  }

  function fmt(v) {
    if (!isFinite(v)) return String(v);
    if (v === 0) return "0";
    var a = Math.abs(v);
    var s = a >= 1e5 || a < 1e-3 ? v.toExponential(1).replace("e+", "e") : String(+v.toPrecision(4));
    return s.replace(/^-/, "−");
  }

  function esc(s) {
    return String(s == null ? "" : s).replace(/[&<>"]/g, function (c) {
      return { "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" }[c];
    });
  }

  function resolve(target) {
    if (typeof target === "string") return document.querySelector(target);
    return target;
  }

  /** "Unit circle" → "unit-circle": an id made from a name. */
  function slug(s) {
    return String(s == null ? "" : s).normalize("NFKD").replace(/[̀-ͯ]/g, "")
      .toLowerCase().replace(/[^a-z0-9]+/g, "-").replace(/^-+|-+$/g, "").slice(0, 32);
  }

  // ---- Scene: ids, roles, visibility, the debate's commands -----------------------------

  /** In the chat's Debate mode (?debate=1): this frame is the one the agent drives. */
  var DEBATE = false;
  try { DEBATE = HOST === "frame" && /[?&]debate=1(&|$)/.test(root.location.search); } catch (e) { DEBATE = false; }

  var MAX_ELEMENTS = 24;
  var MAX_POINTS = 2000;

  /**
   * What a figure's elements look like beyond their spec: a role set by a command, shown or
   * hidden (with its fade), a highlight's pulse. By id, so a page that rebuilds its series on
   * every slider move keeps them.
   */
  var looks = {};
  function look(id) {
    var l = looks[id];
    if (!l) l = looks[id] = { role: undefined, hidden: false, alpha: 1, pulse: 0 };
    return l;
  }
  /** The element in focus (highlighted) and how far: others step back while it pulses. */
  var focus = { id: null, k: 0 };
  /** The role of element `id` (0: none): a command's, else the author's. */
  function roleOf(id, authored) {
    var l = looks[id];
    var r = l && l.role !== undefined ? l.role : authored;
    r = +r || 0;
    return r >= 1 && r <= 4 ? Math.round(r) : 0;
  }
  /** Opacity and line-width factor of element `id` right now. */
  function paintOf(id) {
    var l = looks[id] || { alpha: 1, pulse: 0 };
    var a = l.alpha;
    if (focus.id && focus.id !== id) a *= 1 - 0.6 * focus.k;
    return { alpha: Math.max(0, Math.min(1, a)), width: 1 + 1.6 * l.pulse };
  }

  /** The figures on the page: each lists its elements and can paint (cheap) or redraw. */
  var figures = [];
  function figureOf(id) {
    for (var i = 0; i < figures.length; i++) {
      var els = figures[i].elements();
      for (var j = 0; j < els.length; j++) if (els[j].id === id) return figures[i];
    }
    return null;
  }
  var paintQueued = false;
  function paintAll() {
    if (paintQueued) return;
    paintQueued = true;
    (root.requestAnimationFrame || setTimeout)(function () {
      paintQueued = false;
      figures.forEach(function (f) { try { f.paint(); } catch (e) { /* a figure's own error */ } });
    }, 0);
  }

  // A clock that stops: pausing the debate freezes every animation where it is.
  var clock = { paused: false, offset: 0, at: 0 };
  function now() {
    var t = root.performance && performance.now ? performance.now() : Date.now();
    return (clock.paused ? clock.at : t) - clock.offset;
  }
  var tweens = [];
  var loop = 0;
  function easeInOut(k) { return k < 0.5 ? 4 * k * k * k : 1 - Math.pow(-2 * k + 2, 3) / 2; }
  function frame() {
    loop = 0;
    if (clock.paused) return;
    var t = now();
    var list = tweens.slice();
    list.forEach(function (tw) {
      if (tweens.indexOf(tw) < 0) return;
      var k = Math.max(0, Math.min(1, (t - tw.t0) / tw.ms));
      try { tw.step(k); } catch (e) { /* a page's onChange threw: the tween still ends */ }
      if (k >= 1) {
        tweens.splice(tweens.indexOf(tw), 1);
        if (tw.end) { try { tw.end(); } catch (e) { /* same */ } }
      }
    });
    paintAll();
    if (tweens.length) loop = (root.requestAnimationFrame || setTimeout)(frame, 16);
  }
  function kick() { if (!loop && !clock.paused && tweens.length) loop = (root.requestAnimationFrame || setTimeout)(frame, 16); }
  /** Runs step(k), k from 0 to 1 over ms, under `key` (a new one under the same key replaces it). */
  function animate(key, ms, step, end) {
    stopTween(key, false);
    tweens.push({ key: key, t0: now(), ms: Math.max(1, ms), step: step, end: end });
    kick();
  }
  /** Ends the tween under `key`: at its end state when `finish`, else where it is. */
  function stopTween(key, finish) {
    for (var i = tweens.length - 1; i >= 0; i--) {
      if (tweens[i].key !== key) continue;
      var tw = tweens.splice(i, 1)[0];
      if (finish) { try { tw.step(1); if (tw.end) tw.end(); } catch (e) { /* ignore */ } }
    }
  }
  function pauseAll() {
    if (clock.paused) return;
    clock.at = root.performance && performance.now ? performance.now() : Date.now();
    clock.paused = true;
  }
  function resumeAll() {
    if (!clock.paused) return;
    clock.offset += (root.performance && performance.now ? performance.now() : Date.now()) - clock.at;
    clock.paused = false;
    kick();
  }
  /**
   * Interrupted: what moves stops. A slider stays where it got to; a fade or pulse ends in its
   * own end state (a hide still hides), so nothing is left half done.
   */
  function stopAll() {
    tweens.slice().forEach(function (tw) {
      if (/^set:/.test(tw.key)) stopTween(tw.key, false);
      else stopTween(tw.key, true);
    });
    focus.id = null; focus.k = 0;
    paintAll();
  }

  /** The controls on the page by id: { spec(), get(), apply(v), type, min, max }. */
  var controlsById = {};
  /** The user's own value of each slider the agent has moved since they last touched it. */
  var userValues = {};

  function clampTo(c, v) {
    var lo = c.min, hi = c.max;
    if (!isFinite(v)) v = c.get();
    return Math.max(Math.min(lo, hi), Math.min(Math.max(lo, hi), v));
  }

  /** The agent sets a control: a slider glides there (eased), a switch or choice flips at once. */
  function setControl(id, value, ms) {
    var c = controlsById[id];
    if (!c) throw new Error("no control " + id);
    if (!(id in userValues)) userValues[id] = c.get();
    if (c.type === "toggle") { stopTween("set:" + id); c.apply(value === true || value === "true" || value === 1); return; }
    if (c.type === "select") {
      var ok = (c.options || []).some(function (o) { return String(o) === String(value); });
      if (!ok) throw new Error(id + " has no choice " + value);
      stopTween("set:" + id);
      c.apply(String(value));
      return;
    }
    var to = clampTo(c, +value);
    var from = c.get();
    ms = Math.max(300, Math.min(3000, isFinite(+ms) && +ms > 0 ? +ms : 1500));
    animate("set:" + id, ms, function (k) { c.apply(from + (to - from) * easeInOut(k)); }, function () { c.apply(to); });
  }

  /** The user moved a control: it is theirs again; a glide the agent started on it stops. */
  var userSetTimers = {};
  function userChanged(id) {
    stopTween("set:" + id, false);
    delete userValues[id];
    if (!DEBATE) return;
    clearTimeout(userSetTimers[id]);
    // One event per gesture (its last value), not one per pixel.
    userSetTimers[id] = setTimeout(function () {
      var c = controlsById[id];
      if (c) hostSend({ type: "user_set", id: id, value: c.get() });
      announceScene();
    }, 350);
  }

  /** Back to what the user had set before the agent moved things. */
  function restoreUserValues() {
    var ids = Object.keys(userValues);
    ids.forEach(function (id) {
      var c = controlsById[id];
      var v = userValues[id];
      delete userValues[id];
      if (!c) return;
      if (c.type === "range") {
        var from = c.get();
        animate("set:" + id, 900, function (k) { c.apply(from + (v - from) * easeInOut(k)); }, function () { c.apply(v); });
      } else {
        c.apply(v);
      }
    });
    announceScene();
    return ids.length;
  }

  function showElement(id, on) {
    if (!figureOf(id)) throw new Error("no element " + id);
    var l = look(id);
    l.hidden = !on;
    var from = l.alpha, to = on ? 1 : 0;
    animate("fade:" + id, 400, function (k) { l.alpha = from + (to - from) * k; }, function () { l.alpha = to; });
  }

  function highlightElement(id, ms) {
    ms = Math.max(300, Math.min(3000, isFinite(+ms) && +ms > 0 ? +ms : 1200));
    var c = controlsById[id];
    if (c && c.row) {
      // A control pulses as its row.
      c.row.classList.remove("ink-pulse");
      void c.row.offsetWidth;
      c.row.style.animationDuration = ms + "ms";
      c.row.classList.add("ink-pulse");
      return;
    }
    if (!figureOf(id)) throw new Error("no element " + id);
    var l = look(id);
    focus.id = id;
    animate("pulse:" + id, ms, function (k) {
      var s = Math.sin(2 * Math.PI * k);
      l.pulse = s * s;                       // two beats
      if (focus.id === id) focus.k = Math.sin(Math.PI * k);
    }, function () {
      l.pulse = 0;
      if (focus.id === id) { focus.id = null; focus.k = 0; }
    });
  }

  function setRole(id, role) {
    if (!figureOf(id)) throw new Error("no element " + id);
    var r = Math.round(+role);
    if (!(r >= 0 && r <= 4)) throw new Error("role must be 0 to 4");
    look(id).role = r;
    figures.forEach(function (f) { f.redraw(); });
    announceScene();
  }

  /**
   * One of the debate's commands: {cmd: set|highlight|role|show|hide, id, …}. Throws with a
   * short reason when it cannot be done; nothing else stops.
   */
  function command(cmd) {
    if (!cmd || typeof cmd !== "object") throw new Error("not a command");
    var id = cmd.id == null ? "" : String(cmd.id);
    switch (cmd.cmd) {
      case "set": setControl(id, cmd.value, cmd.ms); break;
      case "highlight": highlightElement(id, cmd.ms); break;
      case "role": setRole(id, cmd.role); break;
      case "show": showElement(id, true); break;
      case "hide": showElement(id, false); break;
      default: throw new Error("unknown command " + cmd.cmd);
    }
  }

  /** Everything the agent can address: controls (with values) and elements (with roles). */
  function sceneOf() {
    var c = colors();
    var controls = Object.keys(controlsById).map(function (id) {
      var s = controlsById[id].spec();
      s.value = controlsById[id].get();
      if (id in userValues) s.userValue = userValues[id];
      return s;
    });
    var elements = [], seen = {}, cut = 0;
    figures.forEach(function (f) {
      cut += f.truncated ? f.truncated() : 0;
      f.elements().forEach(function (e) {
        if (seen[e.id]) return;
        seen[e.id] = true;
        var l = looks[e.id];
        elements.push({ id: e.id, kind: e.kind, name: e.name || "", role: roleOf(e.id, e.role), visible: !(l && l.hidden) });
      });
    });
    return { controls: controls, elements: elements, truncated: cut, roles: c.series.slice(0, 4), dark: !!c.dark };
  }
  var sceneTimer = 0, lastScene = "";
  /** In a debate the chat hears what there is whenever it changes. */
  function announceScene() {
    if (!DEBATE) return;
    clearTimeout(sceneTimer);
    sceneTimer = setTimeout(function () {
      var s = sceneOf();
      s.state = stateOf();
      var key = JSON.stringify(s);
      if (key === lastScene) return;
      lastScene = key;
      s.type = "scene";
      hostSend(s);
    }, 60);
  }
  /** A figure's elements changed (a redraw): the scene may have too. */
  function figureDrawn() { if (DEBATE) announceScene(); }

  /** Puts a scene back as it was (the frame was loaded again, a theme change): no animation. */
  function applyState(st) {
    if (!st || typeof st !== "object") return;
    Object.keys(st.values || {}).forEach(function (id) {
      var c = controlsById[id];
      if (c) { try { c.apply(c.type === "range" ? clampTo(c, +st.values[id]) : st.values[id]); } catch (e) { /* skip */ } }
    });
    Object.keys(st.userValues || {}).forEach(function (id) { if (controlsById[id]) userValues[id] = st.userValues[id]; });
    Object.keys(st.roles || {}).forEach(function (id) { look(id).role = +st.roles[id] || 0; });
    Object.keys(st.hidden || {}).forEach(function (id) {
      var l = look(id);
      l.hidden = !!st.hidden[id];
      l.alpha = l.hidden ? 0 : 1;
    });
    figures.forEach(function (f) { f.redraw(); });
    announceScene();
  }

  /** The figure's state, to be put back with applyState. */
  function stateOf() {
    var values = {}, roles = {}, hidden = {};
    Object.keys(controlsById).forEach(function (id) { values[id] = controlsById[id].get(); });
    Object.keys(looks).forEach(function (id) {
      if (looks[id].role !== undefined) roles[id] = looks[id].role;
      if (looks[id].hidden) hidden[id] = true;
    });
    return { values: values, roles: roles, hidden: hidden, userValues: Object.assign({}, userValues) };
  }

  onHost(function (msg) {
    if (msg.type === "cmd") {
      var res = { type: "cmdResult", seq: msg.seq, ok: true };
      try { command(msg.cmd); } catch (e) { res.ok = false; res.error = String(e && e.message || e); }
      hostSend(res);
    } else if (msg.type === "pause") {
      pauseAll();
    } else if (msg.type === "resume") {
      resumeAll();
    } else if (msg.type === "stop") {
      stopAll();
    } else if (msg.type === "restore") {
      hostSend({ type: "restored", n: restoreUserValues() });
    } else if (msg.type === "state") {
      applyState(msg.state);
    } else if (msg.type === "getState") {
      hostSend({ type: "state", state: stateOf() });
    } else if (msg.type === "scene?") {
      lastScene = "";
      announceScene();
    }
  });

  /** Which element is under (x, y) of figure `f` (its own pixels), within reach of a finger. */
  function nearestOf(cands, x, y, reach) {
    var best = null, bd = reach;
    cands.forEach(function (c) {
      var d = c.dist(x, y);
      if (d < bd) { bd = d; best = c.id; }
    });
    return best;
  }
  function segDist(px, py, ax, ay, bx, by) {
    var dx = bx - ax, dy = by - ay, l2 = dx * dx + dy * dy;
    var t = l2 ? Math.max(0, Math.min(1, ((px - ax) * dx + (py - ay) * dy) / l2)) : 0;
    return Math.hypot(px - (ax + t * dx), py - (ay + t * dy));
  }
  /** Distance from (x, y) to polylines given as arrays of [x, y] (null breaks a line). */
  function polyDist(lines, x, y) {
    var d = Infinity;
    lines.forEach(function (pts) {
      for (var i = 1; i < pts.length; i++) {
        var a = pts[i - 1], b = pts[i];
        if (!a || !b) continue;
        d = Math.min(d, segDist(x, y, a[0], a[1], b[0], b[1]));
      }
      if (pts.length === 1 && pts[0]) d = Math.min(d, Math.hypot(x - pts[0][0], y - pts[0][1]));
    });
    return d;
  }
  /** A tap on a figure: in a debate it stops the agent and says what was tapped. */
  function tapped(id) {
    if (DEBATE) hostSend({ type: "tap", id: id || null });
  }

  /**
   * The height a figure is measured against: the window's, or in the chat (where the window is
   * the figure's own frame, sized from the figure) the screen's.
   */
  function viewH() {
    if (HOST === "frame") return (root.screen && root.screen.height) || 800;
    return root.innerHeight || 800;
  }

  /** Drawn again on the next frame, once, however often asked. */
  function scheduler(fn) {
    var raf = 0;
    return function () {
      if (raf) return;
      raf = (window.requestAnimationFrame || setTimeout)(function () { raf = 0; fn(); }, 0);
    };
  }

  /** Redraws when the element's width changes. */
  function onWidth(el, cb) {
    if (typeof ResizeObserver !== "function") {
      window.addEventListener("resize", cb);
      return { disconnect: function () { window.removeEventListener("resize", cb); } };
    }
    var lastW = 0;
    var ro = new ResizeObserver(function () {
      var w = el.clientWidth;
      if (w !== lastW) { lastW = w; cb(); }
    });
    ro.observe(el);
    return ro;
  }

  /**
   * Two fingers on a figure scroll what it sits in: the chat (told, it scrolls itself and
   * flings on) or, opened as a file, the page. dy is how far the fingers moved down.
   */
  var pageFling = 0;
  function scrollPast(dy) {
    if (HOST === "frame") { hostSend({ type: "scroll", dy: dy }); return; }
    try { root.scrollBy(0, -dy); } catch (e) { /* nothing to scroll */ }
  }
  /** Fingers down again: a scroll still coasting stops where it is. */
  function stopFling() {
    if (HOST === "frame") { hostSend({ type: "fling", v: 0 }); return; }
    if (pageFling) { cancelAnimationFrame(pageFling); pageFling = 0; }
  }
  function flingPast(v) {
    if (HOST === "frame") { hostSend({ type: "fling", v: v }); return; }
    var last = 0;
    var step = function (t) {
      if (last) {
        var dt = Math.min(32, t - last);
        try { root.scrollBy(0, -v * dt); } catch (e) { return; }
        v *= Math.pow(0.995, dt);
      }
      last = t;
      pageFling = Math.abs(v) > 0.02 ? requestAnimationFrame(step) : 0;
    };
    if (Math.abs(v) > 0.1) pageFling = requestAnimationFrame(step);
  }

  /**
   * A figure's drag. In the app a finger takes it at once (touch-action: none) and two fingers
   * scroll past it instead; in a plain browser a sideways move starts it (a vertical swipe stays
   * the page's scroll, which touch-action: pan-y hands to the browser). A pen or mouse drags at once.
   * Two fingers that spread or pinch (h.pinch given) zoom the figure instead of scrolling. A
   * short touch that hardly moved is a tap (h.tap).
   */
  function dragger(el, h) {
    el.style.touchAction = HOST ? "none" : "pan-y";
    var active = null;
    var touches = {};
    // Two fingers down: { y, t, v } of their middle, and how far apart they were. On the screen,
    // not in the page: the figure moves under the fingers as the chat scrolls, and would halve
    // every move otherwise. mode: null (not decided), "scroll" or "pinch".
    var two = null;
    function touchCount() { var n = 0; for (var k in touches) n++; return n; }
    function middle(key) {
      var s = 0, n = 0;
      for (var k in touches) { s += touches[k][key]; n++; }
      return n ? s / n : 0;
    }
    function spread() {
      var p = [];
      for (var k in touches) p.push(touches[k]);
      return p.length >= 2 ? Math.hypot(p[0].sx - p[1].sx, p[0].sy - p[1].sy) : 0;
    }
    el.addEventListener("pointerdown", function (e) {
      if (e.button > 0) return;
      // The figure is drawn again under the finger (a zoom, a slider's redraw): its events must
      // come here, not to the element that was under it and is gone.
      try { el.setPointerCapture(e.pointerId); } catch (x) { /* ok */ }
      if (e.pointerType === "touch") touches[e.pointerId] = { sx: e.screenX, sy: e.screenY, cx: e.clientX, cy: e.clientY };
      // The chat's panel would take a sideways drag for itself: tell it this one is the figure's.
      if (HOST === "frame" && !active && !two) hostSend({ type: "grab" });
      if (HOST && e.pointerType === "touch" && touchCount() >= 2) {
        // A second finger: not the figure's any more, the chat's scroll (the figure keeps
        // the turn it had), or a pinch. Until every finger is up.
        if (active) { active = null; if (h.up) h.up(e, true); }
        if (!two) stopFling();
        two = { y: middle("sy"), t: e.timeStamp, v: 0, d0: spread(), moved: 0, mode: h.pinch ? null : "scroll",
          cx: middle("cx"), cy: middle("cy"), d: spread() };
        e.preventDefault();
        return;
      }
      if (two || active) return;
      active = { id: e.pointerId, x: e.clientX, y: e.clientY, t: e.timeStamp, x0: e.clientX, y0: e.clientY, t0: e.timeStamp, far: false };
      if (h.down) h.down(e);
    });
    el.addEventListener("pointermove", function (e) {
      if (e.pointerType === "touch" && touches[e.pointerId] != null) {
        touches[e.pointerId] = { sx: e.screenX, sy: e.screenY, cx: e.clientX, cy: e.clientY };
      }
      if (two) {
        if (touches[e.pointerId] == null) return;
        var y = middle("sy");
        var dy = y - two.y;
        if (!two.mode) {
          // Spread or pinched by a sixth before moving 24px together: a zoom; else a scroll.
          two.moved += Math.abs(dy);
          var d = spread();
          if (two.d0 > 0 && Math.abs(d / two.d0 - 1) > 0.16) two.mode = "pinch";
          else if (two.moved > 24) two.mode = "scroll";
          two.y = y;
          return;
        }
        if (two.mode === "pinch") {
          var d2 = spread(), cx = middle("cx"), cy = middle("cy");
          if (two.d > 0 && d2 > 0) h.pinch(d2 / two.d, cx, cy, cx - two.cx, cy - two.cy);
          two.d = d2; two.cx = cx; two.cy = cy;
          return;
        }
        if (dy) {
          var dt = Math.max(1, e.timeStamp - two.t);
          two.v = two.v * 0.6 + (dy / dt) * 0.4;
          two.y = y; two.t = e.timeStamp;
          scrollPast(dy);
        }
        return;
      }
      if (!active || e.pointerId !== active.id) { if (h.hover && e.pointerType === "mouse") h.hover(e); return; }
      var dx = e.clientX - active.x, dy2 = e.clientY - active.y;
      active.x = e.clientX; active.y = e.clientY;
      if (Math.hypot(e.clientX - active.x0, e.clientY - active.y0) > 8) active.far = true;
      if (h.move) h.move(e, dx, dy2, e.timeStamp - active.t);
      active.t = e.timeStamp;
    });
    function end(e) {
      if (touches[e.pointerId] != null) {
        delete touches[e.pointerId];
        if (two) {
          var n = touchCount();
          if (n === 1) { two.y = middle("sy"); two.d = 0; two.cx = middle("cx"); two.cy = middle("cy"); }  // one finger left: no jump
          if (n === 0) {
            var v = e.timeStamp - two.t > 80 ? 0 : two.v;
            var wasScroll = two.mode === "scroll";
            two = null;
            if (wasScroll && e.type !== "pointercancel") flingPast(v);
          }
          return;
        }
      }
      if (!active || e.pointerId !== active.id) return;
      var a = active;
      active = null;
      if (h.up) h.up(e, e.type === "pointercancel");
      if (e.type !== "pointercancel" && !a.far && e.timeStamp - a.t0 < 350 && h.tap) h.tap(e);
    }
    el.addEventListener("pointerup", end);
    el.addEventListener("pointercancel", end);
    // A finger lifted where this figure no longer hears it still ends what it began.
    document.addEventListener("pointerup", end, true);
    document.addEventListener("pointercancel", end, true);
    el.addEventListener("pointerleave", function (e) { if (e.pointerType === "mouse" && h.leave) h.leave(e); });
  }

  // ---- 2D plot ------------------------------------------------------------------------

  /** Evaluate a function over a domain; break the line at gaps and poles. */
  function sample(fn, a, b, n) {
    var pts = [];
    for (var i = 0; i <= n; i++) {
      var x = a + ((b - a) * i) / n;
      var y;
      try { y = fn(x); } catch (e) { y = NaN; }
      pts.push([x, typeof y === "number" && isFinite(y) ? y : NaN]);
    }
    return pts;
  }

  /** Every k-th of a long list, so no element has more than MAX_POINTS. */
  function thin(list) {
    if (list.length <= MAX_POINTS) return list;
    var k = Math.ceil(list.length / MAX_POINTS), out = [];
    for (var i = 0; i < list.length; i += k) out.push(list[i]);
    if (out[out.length - 1] !== list[list.length - 1]) out.push(list[list.length - 1]);
    return out;
  }

  /**
   * A grid's lines (or a map's image of them): { lines: [[[x, y], …], …] }. Each point goes
   * from p to (1 - t)·p + t·map(p); t is 1 when not given.
   */
  function gridOf(s) {
    var K = Math.max(2, Math.min(41, Math.round(s.lines || 9)));
    var rx = Array.isArray(s.range) ? s.range : [-1, 1];
    var ry = Array.isArray(s.rangeY) ? s.rangeY : rx;
    var M = Math.max(2, Math.min(Math.floor(MAX_POINTS / (2 * K)) - 1, Math.round(s.n || 60)));
    var t = isFinite(s.t) ? Math.max(0, Math.min(1, +s.t)) : 1;
    var map = typeof s.map === "function" ? s.map : null;
    var at = function (x, y) {
      if (!map || t === 0) return [x, y];
      var q;
      try { q = map(x, y); } catch (e) { q = null; }
      if (!q || !isFinite(q[0]) || !isFinite(q[1])) return [NaN, NaN];
      return [(1 - t) * x + t * q[0], (1 - t) * y + t * q[1]];
    };
    var lines = [];
    for (var i = 0; i < K; i++) {
      var cx = rx[0] + ((rx[1] - rx[0]) * i) / (K - 1);
      var cy = ry[0] + ((ry[1] - ry[0]) * i) / (K - 1);
      var h = [], v = [];
      for (var j = 0; j <= M; j++) {
        h.push(at(rx[0] + ((rx[1] - rx[0]) * j) / M, cy));
        v.push(at(cx, ry[0] + ((ry[1] - ry[0]) * j) / M));
      }
      lines.push(h, v);
    }
    return { lines: lines };
  }

  function dataOf(s, dom) {
    if (s.type === "grid") return gridOf(s);
    if (typeof s.fn === "function") {
      var a = s.domain ? s.domain[0] : dom[0];
      var b = s.domain ? s.domain[1] : dom[1];
      return sample(s.fn, a, b, Math.max(20, Math.min(MAX_POINTS - 1, s.n || 400)));
    }
    var xs = s.x || [];
    var ys = s.y || [];
    var out = [];
    for (var i = 0; i < Math.min(xs.length, ys.length); i++) out.push([+xs[i], +ys[i]]);
    return thin(out);
  }

  /**
   * The elements of a 2D spec, with their ids: series (and grids), marks, vlines, hlines. At
   * most MAX_ELEMENTS; `cut` says how many more there were.
   */
  function elementsOf2d(spec) {
    var out = [], used = {}, all = 0;
    function add(list, kind) {
      (list || []).forEach(function (o, i) {
        if (!o) return;
        all++;
        if (out.length >= MAX_ELEMENTS) return;
        var k = o.type === "grid" ? "grid" : o.bars ? "bars" : kind;
        var id = o.id != null && String(o.id).trim() ? String(o.id).trim().replace(/\s+/g, "-") : (slug(o.name || o.label) || k + (i + 1));
        if (used[id]) id = id + "-" + (i + 1);
        used[id] = true;
        out.push({ id: id, kind: k, name: o.name || o.label || "", role: o.role, o: o, idx: i, list: kind });
      });
    }
    add(spec.series, "series");
    add(spec.marks, "mark");
    add(spec.vlines, "vline");
    add(spec.hlines, "hline");
    return { els: out, cut: all - out.length };
  }

  /**
   * The legend's entries (elements that share a group share one) laid out in rows of width
   * `w`: at most two rows; what does not fit is counted as "+N".
   */
  function legendOf(entries, w) {
    var rows = [[]], x = 0, more = 0;
    var width = function (e) { return 20 + String(e.name).length * 6.3 + 14; };
    entries.forEach(function (e) {
      var ew = width(e);
      if (more) { more++; return; }
      if (x + ew > w && rows[rows.length - 1].length) {
        if (rows.length >= 2) { more = 1; return; }
        rows.push([]);
        x = 0;
      }
      rows[rows.length - 1].push({ e: e, x: x });
      x += ew;
    });
    if (more) {
      // Room for the "+N" at the end of the last row.
      var last = rows[rows.length - 1];
      while (last.length > 1 && last[last.length - 1].x + width(last[last.length - 1].e) + 30 > w) { last.pop(); more++; }
    }
    return { rows: rows, more: more, h: entries.length ? rows.length * 18 + 6 : 0 };
  }

  /** Scales and data of a 2D plot at w × h: everything drawing and scrubbing need. */
  function plotModel(spec, w, h, view) {
    spec = spec || {};
    var listed = elementsOf2d(spec);
    var els = listed.els;
    var series = [], seriesEls = [];
    els.forEach(function (e) { if (e.list === "series") { series.push(e.o); seriesEls.push(e); } });
    var marks = els.filter(function (e) { return e.list === "mark"; });
    var vlines = els.filter(function (e) { return e.list === "vline"; });
    var hlines = els.filter(function (e) { return e.list === "hline"; });
    var xs = spec.x || {};
    var ys = spec.y || {};
    var bars = series.filter(function (s) { return s.bars; })[0];

    var xlo = xs.min, xhi = xs.max;
    var domX = [isFinite(xlo) ? xlo : -5, isFinite(xhi) ? xhi : 5];
    // Zoomed in or out: a function is drawn over what is shown, not over its old range.
    var domFit = view ? [view.x0, view.x1] : domX;
    var sets = series.map(function (s) { return s.bars ? null : dataOf(s, s.domain ? domX : domFit); });
    var minX = Infinity, maxX = -Infinity, minY = Infinity, maxY = -Infinity;
    var see = function (p) {
      if (isFinite(p[0])) { minX = Math.min(minX, p[0]); maxX = Math.max(maxX, p[0]); }
      if (isFinite(p[1])) { minY = Math.min(minY, p[1]); maxY = Math.max(maxY, p[1]); }
    };
    sets.forEach(function (d) {
      if (!d) return;
      if (d.lines) d.lines.forEach(function (l) { l.forEach(see); });
      else d.forEach(see);
    });
    if (bars) {
      minX = -0.5; maxX = bars.bars.length - 0.5;
      bars.bars.forEach(function (v) { minY = Math.min(minY, v, 0); maxY = Math.max(maxY, v, 0); });
    }
    marks.forEach(function (e) {
      var m = e.o;
      minX = Math.min(minX, m.x); maxX = Math.max(maxX, m.x); minY = Math.min(minY, m.y); maxY = Math.max(maxY, m.y);
    });
    if (!isFinite(minX)) { minX = -1; maxX = 1; }
    if (!isFinite(minY)) { minY = -1; maxY = 1; }
    // A function's own range is the x axis (its values at the ends may be non-finite).
    if (!bars && series.some(function (s) { return typeof s.fn === "function" && !s.domain; })) {
      minX = Math.min(minX, domX[0]); maxX = Math.max(maxX, domX[1]);
    }
    if (isFinite(xlo)) minX = xlo;
    if (isFinite(xhi)) maxX = xhi;
    var padY = (maxY - minY || 1) * 0.06;
    var lo = isFinite(ys.min) ? ys.min : minY - padY;
    var hi = isFinite(ys.max) ? ys.max : maxY + padY;
    if (bars && !isFinite(ys.min) && minY >= 0) lo = 0;
    if (hi === lo) { hi += 1; lo -= 1; }
    if (maxX === minX) { maxX += 1; minX -= 1; }
    // A grid keeps its squares square when no axis was given: same units across and up.
    var square = spec.equal === true || (series.some(function (s) { return s.type === "grid"; }) && !isFinite(xlo) && !isFinite(ys.min));
    var home = { x0: minX, x1: maxX, y0: lo, y1: hi };
    if (view) { minX = view.x0; maxX = view.x1; lo = view.y0; hi = view.y1; }

    // The legend: named series (two or more), sharing entries by group.
    var entries = [], byKey = {};
    seriesEls.forEach(function (e) {
      var s = e.o;
      if (!s.name || s.legend === false) return;
      var key = s.group != null ? "g:" + s.group : "e:" + e.id;
      if (byKey[key]) return;
      byKey[key] = { name: s.group != null ? s.group : s.name, el: e, bars: !!s.bars, dashed: !!s.dashed, grid: s.type === "grid" };
      entries.push(byKey[key]);
    });
    var showLegend = spec.legend !== false && entries.length > 1;
    var m = { l: 40, r: 12, t: 12, b: 26 + (xs.label ? 18 : 0) };
    var legend = showLegend ? legendOf(entries, Math.max(80, w - 8)) : { rows: [], more: 0, h: 0 };
    m.t += legend.h;
    if (ys.label) m.l += 16;
    var pw = Math.max(40, w - m.l - m.r);
    var ph = Math.max(40, h - m.t - m.b);
    if (square && !view) {
      // Widen whichever axis is short so one unit is as long across as up.
      var ux = (maxX - minX) / pw, uy = (hi - lo) / ph;
      if (ux > uy) { var cy = (hi + lo) / 2; hi = cy + (ux * ph) / 2; lo = cy - (ux * ph) / 2; }
      else { var cx = (maxX + minX) / 2; maxX = cx + (uy * pw) / 2; minX = cx - (uy * pw) / 2; }
      home = { x0: minX, x1: maxX, y0: lo, y1: hi };
    }
    return {
      spec: spec, series: series, seriesEls: seriesEls, els: els, cut: listed.cut, marks: marks, vlines: vlines, hlines: hlines,
      sets: sets, bars: bars, xs: xs, ys: ys, home: home,
      minX: minX, maxX: maxX, lo: lo, hi: hi, m: m, pw: pw, ph: ph, w: w, h: h, showLegend: showLegend, legend: legend, entries: entries,
      X: function (v) { return m.l + ((v - minX) / (maxX - minX)) * pw; },
      Y: function (v) { return m.t + ph - ((v - lo) / (hi - lo)) * ph; },
      invX: function (px) { return minX + ((px - m.l) / pw) * (maxX - minX); },
      invY: function (py) { return lo + ((m.t + ph - py) / ph) * (hi - lo); },
    };
  }

  /** The colour of an element: its role's, else its own, else the series colour of its place. */
  function colorOfEl(e, c, fallback) {
    var r = roleOf(e.id, e.role);
    if (r) return c.series[r - 1];
    return (e.o && e.o.color) || fallback;
  }
  /**
   * Whether any element on the page has a role. Then the role colours are what the eye follows:
   * an element without one is drawn in the quiet text colour, never in a role's colour.
   */
  function anyRoles() {
    for (var i = 0; i < figures.length; i++) {
      var els = figures[i].elements();
      for (var j = 0; j < els.length; j++) if (roleOf(els[j].id, els[j].role)) return true;
    }
    return false;
  }
  function seriesColor(c, idx, quiet) {
    return quiet ? c.muted : c.series[idx % c.series.length];
  }
  function colorOf(md, c, idx) {
    var e = md.seriesEls[idx];
    return colorOfEl(e, c, seriesColor(c, idx, md.quiet));
  }

  /** A short name at an element ("r" at its line), in its colour; single letters in italics. */
  function labelSvg(text, x, y, color, anchor, bg) {
    var single = /^[A-Za-zα-ωΑ-Ω]$/.test(text);
    var f = single ? "font-family=\"Georgia, 'Times New Roman', serif\" font-style=\"italic\" font-size=\"15\"" : 'font-family=\'' + FONT.replace(/"/g, "") + '\' font-size="12" font-weight="500"';
    return '<text x="' + x.toFixed(1) + '" y="' + y.toFixed(1) + '" text-anchor="' + (anchor || "start") + '" fill="' + color + '" ' + f +
        ' paint-order="stroke" stroke="' + (bg || "transparent") + '" stroke-opacity="0.85" stroke-width="2.5" stroke-linejoin="round">' + esc(text) + "</text>";
  }

  /** An element's group: its look (fade, pulse) is set on it without drawing again. */
  function groupOpen(id) {
    var p = paintOf(id);
    return '<g data-ink="' + esc(id) + '" style="opacity:' + p.alpha.toFixed(3) + ";--w:" + p.width.toFixed(3) + '">';
  }

  /**
   * The plot as an SVG string at `w` × `h` CSS pixels. Pure: no DOM, so it can be checked
   * anywhere. `c` is a colors() object; `view` an optional zoomed range { x0, x1, y0, y1 }.
   */
  function plotSvg(spec, c, w, h, view) {
    var md = plotModel(spec, w, h, view);
    md.quiet = anyRoles() || md.els.some(function (e) { return roleOf(e.id, e.role); });
    var m = md.m, pw = md.pw, ph = md.ph, X = md.X, Y = md.Y, lo = md.lo, hi = md.hi;
    var minX = md.minX, maxX = md.maxX, xs = md.xs, ys = md.ys, bars = md.bars;
    spec = md.spec;

    var font = 'font-family=\'' + FONT.replace(/"/g, "") + '\' font-size="11"';
    var o = [];
    o.push('<svg xmlns="' + SVG_NS + '" viewBox="0 0 ' + w + " " + h + '" width="' + w + '" height="' + h + '" role="img" style="font-variant-numeric: tabular-nums">');
    var clipId = "inkclip" + Math.random().toString(36).slice(2, 8);
    o.push('<defs><clipPath id="' + clipId + '"><rect x="' + m.l + '" y="' + (m.t - 2) + '" width="' + pw + '" height="' + (ph + 4) + '"/></clipPath></defs>');

    // Grid: hairlines across, recessive; the zero lines a step stronger.
    var xt = bars ? bars.bars.map(function (_, i) { return i; }) : niceTicks(minX, maxX, Math.max(3, Math.round(pw / 72)));
    var yt = niceTicks(lo, hi, Math.max(3, Math.round(ph / 44)));
    xt = xt.filter(function (t) { return t >= minX - 1e-9 && t <= maxX + 1e-9; });
    yt = yt.filter(function (t) { return t >= lo - 1e-9 && t <= hi + 1e-9; });
    if (spec.grid !== false) {
      yt.forEach(function (t) {
        o.push('<line x1="' + m.l + '" x2="' + (m.l + pw) + '" y1="' + Y(t) + '" y2="' + Y(t) + '" stroke="' + c.grid + '" stroke-width="1"/>');
      });
    }
    var ax0 = Math.min(Math.max(0, lo), hi);
    var ay0 = Math.min(Math.max(0, minX), maxX);
    o.push('<line x1="' + m.l + '" x2="' + (m.l + pw) + '" y1="' + Y(ax0) + '" y2="' + Y(ax0) + '" stroke="' + c.outline + '" stroke-width="1"/>');
    if (!bars && minX < 0 && maxX > 0) {
      o.push('<line y1="' + m.t + '" y2="' + (m.t + ph) + '" x1="' + X(ay0) + '" x2="' + X(ay0) + '" stroke="' + c.outline + '" stroke-width="1"/>');
    }
    yt.forEach(function (t) {
      o.push('<text x="' + (m.l - 8) + '" y="' + (Y(t) + 4) + '" text-anchor="end" fill="' + c.muted + '" ' + font + ">" + esc(fmt(t)) + "</text>");
    });
    xt.forEach(function (t, i) {
      var label = bars && bars.labels ? bars.labels[i] : fmt(t);
      o.push('<text x="' + X(t) + '" y="' + (m.t + ph + 17) + '" text-anchor="middle" fill="' + c.muted + '" ' + font + ">" + esc(label) + "</text>");
    });
    var title = 'font-family=\'' + FONT.replace(/"/g, "") + '\' font-size="12" font-weight="500"';
    if (xs.label) o.push('<text x="' + (m.l + pw / 2) + '" y="' + (md.h - 6) + '" text-anchor="middle" fill="' + c.fg + '" ' + title + ">" + esc(xs.label) + "</text>");
    if (ys.label) o.push('<text transform="translate(12 ' + (m.t + ph / 2) + ') rotate(-90)" text-anchor="middle" fill="' + c.fg + '" ' + title + ">" + esc(ys.label) + "</text>");

    // Reference lines.
    md.vlines.forEach(function (e) {
      var l = e.o;
      if (l.x < minX || l.x > maxX) return;
      var col = colorOfEl(e, c, c.muted);
      o.push(groupOpen(e.id));
      o.push('<line x1="' + X(l.x) + '" x2="' + X(l.x) + '" y1="' + m.t + '" y2="' + (m.t + ph) + '" stroke="' + col + '" style="stroke-width:calc(1px * var(--w,1))"' + (l.dashed === false ? "" : ' stroke-dasharray="4 4"') + "/>");
      if (l.label) o.push('<text x="' + (X(l.x) + 5) + '" y="' + (m.t + 12) + '" fill="' + col + '" ' + font + ">" + esc(l.label) + "</text>");
      o.push("</g>");
    });
    md.hlines.forEach(function (e) {
      var l = e.o;
      if (l.y < lo || l.y > hi) return;
      var col = colorOfEl(e, c, c.muted);
      o.push(groupOpen(e.id));
      o.push('<line y1="' + Y(l.y) + '" y2="' + Y(l.y) + '" x1="' + m.l + '" x2="' + (m.l + pw) + '" stroke="' + col + '" style="stroke-width:calc(1px * var(--w,1))"' + (l.dashed === false ? "" : ' stroke-dasharray="4 4"') + "/>");
      if (l.label) o.push('<text x="' + (m.l + pw - 4) + '" y="' + (Y(l.y) - 5) + '" text-anchor="end" fill="' + col + '" ' + font + ">" + esc(l.label) + "</text>");
      o.push("</g>");
    });

    // Series.
    var labels = [];
    o.push('<g clip-path="url(#' + clipId + ')">');
    md.series.forEach(function (s, idx) {
      var e = md.seriesEls[idx];
      var color = colorOf(md, c, idx);
      o.push(groupOpen(e.id));
      if (s.bars) {
        // Thin columns from one baseline: a rounded data end, square at the baseline.
        var bw = Math.min(24, (pw / s.bars.length) * 0.6);
        s.bars.forEach(function (v, i) {
          var x0 = X(i) - bw / 2, x1 = x0 + bw;
          var yb = Y(ax0), yt2 = Y(v);
          var r = Math.min(4, Math.abs(yb - yt2) / 2, bw / 2);
          var up = yt2 < yb;
          var d = up
            ? "M" + x0 + " " + yb + "V" + (yt2 + r) + "Q" + x0 + " " + yt2 + " " + (x0 + r) + " " + yt2 + "H" + (x1 - r) + "Q" + x1 + " " + yt2 + " " + x1 + " " + (yt2 + r) + "V" + yb + "Z"
            : "M" + x0 + " " + yb + "V" + (yt2 - r) + "Q" + x0 + " " + yt2 + " " + (x0 + r) + " " + yt2 + "H" + (x1 - r) + "Q" + x1 + " " + yt2 + " " + x1 + " " + (yt2 - r) + "V" + yb + "Z";
          o.push('<path d="' + d + '" fill="' + color + '"/>');
        });
        o.push("</g>");
        return;
      }
      var d = md.sets[idx];
      var lines = d.lines || [d];
      var path = "";
      var lastIn = null;
      var mid = null;
      if (s.labelAt === "middle" && !d.lines && d.length >= 2) {
        // A segment (a radius, a vector): its name beside its middle.
        var a0 = d[0], a1 = d[d.length - 1];
        if (isFinite(a0[0]) && isFinite(a0[1]) && isFinite(a1[0]) && isFinite(a1[1])) {
          var mx = (X(a0[0]) + X(a1[0])) / 2, my = (Y(a0[1]) + Y(a1[1])) / 2;
          var dx = X(a1[0]) - X(a0[0]), dy = Y(a1[1]) - Y(a0[1]), dl = Math.hypot(dx, dy) || 1;
          var nxp = -dy / dl, nyp = dx / dl;
          if (nyp > 0) { nxp = -nxp; nyp = -nyp; }  // the side above the line
          mid = [mx + nxp * 10, my + nyp * 10 + 4, nxp < -0.3 ? "end" : nxp > 0.3 ? "start" : "middle"];
        }
      }
      lines.forEach(function (pts) {
        var pen = false, lastPy = 0;
        pts.forEach(function (p) {
          if (!isFinite(p[1]) || !isFinite(p[0])) { pen = false; return; }
          var py = Math.max(-1e4, Math.min(1e4, Y(p[1])));
          var px = Math.max(-1e4, Math.min(1e4, X(p[0])));
          // A jump of more than the plot's height between neighbours (a pole) is a break, not a line.
          if (pen && s.fn && Math.abs(py - lastPy) > ph * 1.2) pen = false;
          path += (pen ? "L" : "M") + px.toFixed(1) + " " + py.toFixed(1);
          lastPy = py;
          pen = true;
          if (px >= m.l && px <= m.l + pw && py >= m.t && py <= m.t + ph) lastIn = [px, py];
        });
      });
      if (s.area && path && d.length) {
        o.push('<path d="' + path + "L" + X(d[d.length - 1][0]).toFixed(1) + " " + Y(ax0) + "L" + X(d[0][0]).toFixed(1) + " " + Y(ax0) + 'Z" fill="' + color + '" opacity="0.12"/>');
      }
      if (s.line !== false && path) {
        var sw = s.type === "grid" ? 1.25 : (+s.width > 0 ? +s.width : 2);
        o.push('<path d="' + path + '" fill="none" stroke="' + color + '" style="stroke-width:calc(' + sw + 'px * var(--w,1))" stroke-linejoin="round" stroke-linecap="round"' + (s.dashed ? ' stroke-dasharray="6 4"' : "") + "/>");
      }
      if (!d.lines && (s.points || s.line === false)) {
        d.forEach(function (p) {
          if (isFinite(p[0]) && isFinite(p[1])) o.push('<circle cx="' + X(p[0]).toFixed(1) + '" cy="' + Y(p[1]).toFixed(1) + '" r="4" fill="' + color + '" stroke="' + c.bg + '" stroke-width="2"/>');
        });
      }
      o.push("</g>");
      if (s.label && mid) labels.push({ id: e.id, text: String(s.label), x: mid[0], y: mid[1], color: color, anchor: mid[2] });
      else if (s.label && lastIn) labels.push({ id: e.id, text: String(s.label), x: Math.min(lastIn[0] + 6, m.l + pw - 4), y: lastIn[1] - 6, color: color, anchor: lastIn[0] + 14 > m.l + pw ? "end" : "start" });
    });
    o.push("</g>");
    labels.forEach(function (l) { o.push(groupOpen(l.id) + labelSvg(l.text, l.x, l.y, l.color, l.anchor, c.bg) + "</g>"); });

    // Marks.
    md.marks.forEach(function (e) {
      var mk = e.o;
      var col = colorOfEl(e, c, c.fg);
      o.push(groupOpen(e.id));
      o.push('<circle cx="' + X(mk.x) + '" cy="' + Y(mk.y) + '" style="r:calc(4.5px * var(--w,1))" r="4.5" fill="' + col + '" stroke="' + c.bg + '" stroke-width="2"/>');
      if (mk.label) o.push(labelSvg(String(mk.label), X(mk.x) + 9, Y(mk.y) - 9, col, "start", c.bg));
      o.push("</g>");
    });

    // Legend: a short line key (or a square for bars) and the name in text colour; rows of it.
    if (md.showLegend) {
      md.legend.rows.forEach(function (row, ri) {
        var ly = 11 + ri * 18;
        row.forEach(function (it) {
          var en = it.e, lx = 4 + it.x;
          var color = colorOfEl(en.el, c, colorOf(md, c, en.el.idx));
          o.push(groupOpen(en.el.id));
          if (en.bars) o.push('<rect x="' + lx + '" y="' + (ly - 5) + '" width="10" height="10" rx="3" fill="' + color + '"/>');
          else o.push('<line x1="' + lx + '" x2="' + (lx + 14) + '" y1="' + ly + '" y2="' + ly + '" stroke="' + color + '" stroke-width="' + (en.grid ? 1.5 : 2.5) + '" stroke-linecap="round"' + (en.dashed ? ' stroke-dasharray="4 3"' : "") + "/>");
          o.push('<text x="' + (lx + 20) + '" y="' + (ly + 4) + '" fill="' + c.fg + '" ' + font + ">" + esc(en.name) + "</text>");
          o.push("</g>");
        });
      });
      if (md.legend.more) {
        var lr = md.legend.rows[md.legend.rows.length - 1];
        var li = lr[lr.length - 1];
        var mx = li ? 4 + li.x + 20 + String(li.e.name).length * 6.3 + 14 : 4;
        o.push('<text x="' + mx + '" y="' + (15 + (md.legend.rows.length - 1) * 18) + '" fill="' + c.muted + '" ' + font + ">+" + md.legend.more + "</text>");
      }
    }
    o.push("</svg>");
    return o.join("");
  }

  /** The value of series `idx` at x (a function's own value, or the nearest data point). */
  function valueAt(md, idx, x) {
    var s = md.series[idx];
    if (s.bars || s.type === "grid") return null;
    var l = looks[md.seriesEls[idx].id];
    if (l && l.hidden) return null;
    if (typeof s.fn === "function") {
      if (s.domain && (x < s.domain[0] || x > s.domain[1])) return null;
      var y;
      try { y = s.fn(x); } catch (e) { y = NaN; }
      return isFinite(y) ? [x, y] : null;
    }
    var d = md.sets[idx], best = null, bd = Infinity;
    for (var i = 0; i < d.length; i++) {
      var dd = Math.abs(d[i][0] - x);
      if (dd < bd && isFinite(d[i][1])) { bd = dd; best = d[i]; }
    }
    return best;
  }

  /** Where a finger can find each element of a 2D plot: distance functions in plot pixels. */
  function hitsOf2d(md) {
    var out = [];
    var hidden = function (id) { var l = looks[id]; return l && l.hidden; };
    md.series.forEach(function (s, idx) {
      var e = md.seriesEls[idx];
      if (hidden(e.id)) return;
      if (s.bars) {
        var bw = Math.min(24, (md.pw / s.bars.length) * 0.6);
        out.push({ id: e.id, dist: function (x, y) {
          var best = Infinity;
          s.bars.forEach(function (v, i) {
            var x0 = md.X(i) - bw / 2, x1 = x0 + bw, ya = md.Y(0), yb = md.Y(v);
            var dx = x < x0 ? x0 - x : x > x1 ? x - x1 : 0;
            var dy = y < Math.min(ya, yb) ? Math.min(ya, yb) - y : y > Math.max(ya, yb) ? y - Math.max(ya, yb) : 0;
            best = Math.min(best, Math.hypot(dx, dy));
          });
          return best;
        } });
        return;
      }
      var d = md.sets[idx];
      var lines = (d.lines || [d]).map(function (pts) {
        return pts.map(function (p) { return isFinite(p[0]) && isFinite(p[1]) ? [md.X(p[0]), md.Y(p[1])] : null; });
      });
      out.push({ id: e.id, dist: function (x, y) { return polyDist(lines, x, y); } });
    });
    md.marks.forEach(function (e) {
      if (hidden(e.id)) return;
      var px = md.X(e.o.x), py = md.Y(e.o.y);
      out.push({ id: e.id, dist: function (x, y) { return Math.hypot(x - px, y - py) - 4; } });
    });
    md.vlines.forEach(function (e) {
      if (hidden(e.id)) return;
      var px = md.X(e.o.x);
      out.push({ id: e.id, dist: function (x) { return Math.abs(x - px) + 2; } });
    });
    md.hlines.forEach(function (e) {
      if (hidden(e.id)) return;
      var py = md.Y(e.o.y);
      out.push({ id: e.id, dist: function (x, y) { return Math.abs(y - py) + 2; } });
    });
    return out;
  }

  /** How tall a figure may be: a share of the screen (less in a debate, where more goes under it). */
  function maxFigureH(min) {
    return Math.max(min, Math.round(viewH() * (DEBATE ? 0.42 : 0.62)));
  }

  function plot(target, spec) {
    var el = resolve(target);
    if (!el) throw new Error("Ink.plot: no element " + target);
    var current = spec || {};
    var md = null;
    var view = null;   // zoomed: { x0, x1, y0, y1 }
    if (getComputedStyle(el).position === "static") el.style.position = "relative";
    el.classList.add("ink-plot");
    var layer = document.createElement("div");
    layer.className = "ink-plot-svg";
    var probe = document.createElement("div");
    probe.className = "ink-scrub";
    var tip = document.createElement("div");
    tip.className = "ink-tip";
    el.innerHTML = "";
    el.appendChild(layer);
    el.appendChild(probe);
    el.appendChild(tip);
    var scrubX = null;

    function draw() {
      var w = Math.max(160, Math.round(el.clientWidth || 320));
      var h = Math.round(w * (current.aspect || 0.62));
      h = Math.min(h, maxFigureH(200));
      var c = colors();
      layer.innerHTML = plotSvg(current, c, w, h, view);
      md = plotModel(current, w, h, view);
      md.quiet = anyRoles();
      var svg = layer.firstChild;
      if (svg && svg.style) { svg.style.display = "block"; svg.style.maxWidth = "100%"; svg.style.height = "auto"; }
      if (scrubX != null) scrub(scrubX);
      figureDrawn();
    }
    var schedule = scheduler(draw);

    /** Fades and pulses: set on each element's group, nothing drawn again. */
    function paint() {
      var gs = layer.querySelectorAll("g[data-ink]");
      for (var i = 0; i < gs.length; i++) {
        var p = paintOf(gs[i].getAttribute("data-ink"));
        gs[i].style.opacity = p.alpha.toFixed(3);
        gs[i].style.setProperty("--w", p.width.toFixed(3));
      }
    }

    /** The crosshair at a pointer's x: every series' value there, in one readout. */
    function scrub(px) {
      if (!md || md.bars) return hideScrub();
      var c = colors();
      var x = md.invX(Math.max(md.m.l, Math.min(md.m.l + md.pw, px)));
      var rows = [], dots = [];
      md.series.forEach(function (s, idx) {
        var p = valueAt(md, idx, x);
        if (!p || p[1] < md.lo || p[1] > md.hi) return;
        var color = colorOf(md, c, idx);
        rows.push({ name: s.name || "", y: p[1], color: color });
        dots.push('<circle cx="' + md.X(p[0]).toFixed(1) + '" cy="' + md.Y(p[1]).toFixed(1) + '" r="4.5" fill="' + color + '" stroke="' + c.bg + '" stroke-width="2"/>');
      });
      if (!rows.length) return hideScrub();
      var snapX = md.series.length && !md.series[0].fn ? (valueAt(md, 0, x) || [x])[0] : x;
      var sx = md.X(snapX);
      scrubX = px;
      probe.innerHTML = '<svg width="' + md.w + '" height="' + md.h + '" style="display:block;max-width:100%;height:auto" viewBox="0 0 ' + md.w + " " + md.h + '">' +
        '<line x1="' + sx + '" x2="' + sx + '" y1="' + md.m.t + '" y2="' + (md.m.t + md.ph) + '" stroke="' + c.muted + '" stroke-width="1"/>' + dots.join("") + "</svg>";
      probe.style.opacity = "1";
      tip.innerHTML = "";
      var head = document.createElement("div");
      head.className = "ink-tip-x";
      head.textContent = (md.xs.label ? md.xs.label + " = " : "") + fmt(snapX);
      tip.appendChild(head);
      rows.forEach(function (r) {
        var row = document.createElement("div");
        row.className = "ink-tip-row";
        var key = document.createElement("span");
        key.className = "ink-tip-key";
        key.style.background = r.color;
        var val = document.createElement("b");
        val.textContent = fmt(r.y);
        row.appendChild(key);
        row.appendChild(val);
        if (r.name && rows.length > 1) {
          var nm = document.createElement("span");
          nm.textContent = r.name;
          row.appendChild(nm);
        }
        tip.appendChild(row);
      });
      tip.style.opacity = rows.length ? "1" : "0";
      var scale = el.clientWidth / md.w;
      var left = sx * scale + 12;
      var tw = tip.offsetWidth || 90;
      if (left + tw > el.clientWidth - 4) left = sx * scale - tw - 12;
      tip.style.transform = "translate(" + Math.max(0, left) + "px," + (md.m.t * scale) + "px)";
    }
    var hideTimer = 0;
    function hideScrub(later) {
      clearTimeout(hideTimer);
      var go = function () { scrubX = null; probe.style.opacity = "0"; tip.style.opacity = "0"; };
      if (later) hideTimer = setTimeout(go, 1400); else go();
    }
    function local(e) {
      var r = el.getBoundingClientRect();
      var k = (md ? md.w : r.width) / (r.width || 1);
      return [(e.clientX - r.left) * k, (e.clientY - r.top) * k, k];
    }
    function localX(e) { return local(e)[0]; }
    var lastTap = 0;
    dragger(el, {
      down: function (e) { if (e.pointerType !== "touch") { clearTimeout(hideTimer); scrub(localX(e)); } },
      move: function (e) { clearTimeout(hideTimer); scrub(localX(e)); },
      hover: function (e) { clearTimeout(hideTimer); scrub(localX(e)); },
      up: function (e, cancelled) { hideScrub(!cancelled); },
      leave: function () { hideScrub(); },
      tap: function (e) {
        // Twice quickly on a zoomed graph: back to the whole of it.
        if (view && e.timeStamp - lastTap < 320) { view = null; schedule(); lastTap = 0; return; }
        lastTap = e.timeStamp;
        if (!md) return;
        var p = local(e);
        tapped(nearestOf(hitsOf2d(md), p[0], p[1], 22 * p[2]));
      },
      pinch: function (scale, cx, cy, dx, dy) {
        if (!md || md.bars) return;
        var r = el.getBoundingClientRect();
        var k = md.w / (r.width || 1);
        var px = (cx - r.left) * k, py = (cy - r.top) * k;
        var v = view || { x0: md.minX, x1: md.maxX, y0: md.lo, y1: md.hi };
        var fx = md.invX(px), fy = md.invY(py);
        var s = Math.max(0.5, Math.min(2, scale));
        var ux = (v.x1 - v.x0) / md.pw, uy = (v.y1 - v.y0) / md.ph;
        // Zoom about the fingers' middle, and follow it as it moves.
        var nv = {
          x0: fx - (fx - v.x0) / s - dx * k * ux, x1: fx + (v.x1 - fx) / s - dx * k * ux,
          y0: fy - (fy - v.y0) / s + dy * k * uy, y1: fy + (v.y1 - fy) / s + dy * k * uy,
        };
        var span = (md.home.x1 - md.home.x0) || 1;
        if (nv.x1 - nv.x0 < span * 1e-4 || nv.x1 - nv.x0 > span * 1e4) return;
        view = nv;
        hideScrub();
        schedule();
      },
    });

    var fig = {
      elements: function () { return md ? md.els : elementsOf2d(current).els; },
      truncated: function () { return md ? md.cut : 0; },
      paint: paint,
      redraw: schedule,
    };
    figures.push(fig);
    var ro = onWidth(el, schedule);
    onTheme(schedule);
    draw();
    return {
      update: function (partial) {
        current = Object.assign({}, current, partial || {});
        schedule();
      },
      destroy: function () {
        if (ro) ro.disconnect();
        el.innerHTML = "";
        var i = figures.indexOf(fig);
        if (i >= 0) figures.splice(i, 1);
      },
    };
  }

  // ---- 3D plot ------------------------------------------------------------------------

  /**
   * A surface z = f(x, y) (and curves, points) in a box, turned by dragging. Drawn on a canvas:
   * the back walls with their grid, the surface shaded and coloured by height on the theme's
   * sequential ramp, a hairline mesh, then axes with ticks on the edges nearest the reader.
   */
  function plot3d(target, spec) {
    var el = resolve(target);
    if (!el) throw new Error("Ink.plot3d: no element " + target);
    var current = spec || {};
    var view = {
      az: current.view && isFinite(current.view.azimuth) ? current.view.azimuth : -0.75,
      el: current.view && isFinite(current.view.elevation) ? current.view.elevation : 0.5,
    };
    var home = { az: view.az, el: view.el };
    el.classList.add("ink-plot3d");
    el.innerHTML = "";
    var cv = document.createElement("canvas");
    cv.style.display = "block";
    cv.style.width = "100%";
    cv.setAttribute("role", "img");
    el.appendChild(cv);
    var ctx = cv.getContext("2d");
    var cache = null;
    var hits = [];

    /** Grid of the surface in data units, and the fitted ranges. */
    function model() {
      var xs = current.x || {}, ys = current.y || {}, zs = current.z || {};
      var x0 = isFinite(xs.min) ? xs.min : -3, x1 = isFinite(xs.max) ? xs.max : 3;
      var y0 = isFinite(ys.min) ? ys.min : -3, y1 = isFinite(ys.max) ? ys.max : 3;
      var grid = null, gx = [], gy = [];
      if (current.surface && current.surface.z) {
        gx = current.surface.x || current.surface.z.map(function (_, i) { return i; });
        gy = current.surface.y || (current.surface.z[0] || []).map(function (_, j) { return j; });
        if (!isFinite(xs.min)) x0 = Math.min.apply(null, gx);
        if (!isFinite(xs.max)) x1 = Math.max.apply(null, gx);
        if (!isFinite(ys.min)) y0 = Math.min.apply(null, gy);
        if (!isFinite(ys.max)) y1 = Math.max.apply(null, gy);
        grid = current.surface.z.map(function (row) { return row.map(function (v) { return isFinite(v) ? +v : NaN; }); });
      } else if (typeof current.fn === "function") {
        var n = Math.max(8, Math.min(80, current.n || 36));
        grid = [];
        for (var i = 0; i <= n; i++) {
          gx.push(x0 + ((x1 - x0) * i) / n);
          gy.push(y0 + ((y1 - y0) * i) / n);
        }
        for (i = 0; i <= n; i++) {
          var row = [];
          for (var j = 0; j <= n; j++) {
            var z;
            try { z = current.fn(gx[i], gy[j]); } catch (e) { z = NaN; }
            row.push(typeof z === "number" && isFinite(z) ? z : NaN);
          }
          grid.push(row);
        }
      }
      // Elements: the surface, curves, points; ids as in 2D, at most MAX_ELEMENTS.
      var used = {}, els = [], all = 0;
      var idFor = function (o, kind, i) {
        var id = o.id != null && String(o.id).trim() ? String(o.id).trim().replace(/\s+/g, "-") : (slug(o.name || o.label) || kind + (i + 1));
        if (used[id]) id = id + "-" + (i + 1);
        used[id] = true;
        return id;
      };
      if (grid) {
        all++;
        els.push({ id: idFor({ id: current.id || "surface", name: current.name }, "surface", 0), kind: "surface", name: current.name || "surface", role: current.role });
      }
      var okPt = function (p) { return p && isFinite(p[0]) && isFinite(p[1]) && isFinite(p[2]) ? p : null; };
      var curves = [];
      (current.curves || []).forEach(function (cu, ci) {
        if (!cu) return;
        all++;
        if (els.length >= MAX_ELEMENTS) return;
        var lines = [];
        if (Array.isArray(cu.lines)) {
          // Many polylines, one element: no more than MAX_POINTS in all.
          var total = 0;
          cu.lines.forEach(function (l) { if (Array.isArray(l)) total += l.length; });
          var k = Math.max(1, Math.ceil(total / MAX_POINTS));
          cu.lines.forEach(function (l) {
            if (!Array.isArray(l)) return;
            var pts = [];
            for (var q = 0; q < l.length; q += k) pts.push(okPt(l[q]));
            if (k > 1 && l.length && (l.length - 1) % k) pts.push(okPt(l[l.length - 1]));
            lines.push(pts);
          });
        } else if (typeof cu.fn === "function") {
          var a = cu.domain ? cu.domain[0] : 0, b = cu.domain ? cu.domain[1] : 1;
          var m = Math.max(20, Math.min(MAX_POINTS - 1, cu.n || 300)), pts2 = [];
          for (var k2 = 0; k2 <= m; k2++) {
            var p;
            try { p = cu.fn(a + ((b - a) * k2) / m); } catch (e) { p = null; }
            pts2.push(okPt(p));
          }
          lines.push(pts2);
        }
        var e = { id: idFor(cu, "curve", ci), kind: "curve", name: cu.name || cu.label || "", role: cu.role, o: cu, idx: ci };
        els.push(e);
        curves.push({ el: e, name: cu.name, color: cu.color, lines: lines, pts: lines[0] || [] });
      });
      var points = [];
      (current.points || []).forEach(function (p, pi) {
        if (!p) return;
        all++;
        if (els.length >= MAX_ELEMENTS) return;
        var e = { id: idFor({ id: p.id, name: p.name || p.label }, "point", pi), kind: "point", name: p.name || p.label || "", role: p.role, o: p };
        els.push(e);
        if (isFinite(p.x) && isFinite(p.y) && isFinite(p.z)) points.push({ x: p.x, y: p.y, z: p.z, label: p.label, color: p.color, el: e });
      });
      var zlo = Infinity, zhi = -Infinity;
      var see = function (v) { if (isFinite(v)) { zlo = Math.min(zlo, v); zhi = Math.max(zhi, v); } };
      if (grid) grid.forEach(function (r) { r.forEach(see); });
      curves.forEach(function (cu) { cu.lines.forEach(function (l) { l.forEach(function (p) { if (p) see(p[2]); }); }); });
      points.forEach(function (p) { see(p.z); });
      if (!(curves.length || grid)) {
        points.forEach(function (p) { x0 = Math.min(x0, p.x); x1 = Math.max(x1, p.x); y0 = Math.min(y0, p.y); y1 = Math.max(y1, p.y); });
      }
      if (!isFinite(zlo)) { zlo = -1; zhi = 1; }
      if (zhi === zlo) { zhi += 1; zlo -= 1; }
      var cLo = zlo, cHi = zhi;   // the colour follows the data, not the box
      if (isFinite(zs.min)) zlo = zs.min;
      if (isFinite(zs.max)) zhi = zs.max;
      var zt = niceTicks(zlo, zhi, 4);
      if (!isFinite(zs.min)) zlo = Math.min(zlo, zt[0]);
      if (!isFinite(zs.max)) zhi = Math.max(zhi, zt[zt.length - 1]);
      return {
        x0: x0, x1: x1, y0: y0, y1: y1, z0: zlo, z1: zhi, cLo: cLo, cHi: cHi,
        grid: grid, gx: gx, gy: gy, curves: curves, points: points, xs: xs, ys: ys, zs: zs,
        els: els, cut: all - els.length, surfaceEl: grid ? els[0] : null,
      };
    }

    function draw() {
      if (!cache) cache = model();
      var md = cache;
      var c = colors();
      var rampFn = rampOf(c);
      var W = Math.max(200, Math.round(el.clientWidth || 340));
      var H = Math.round(W * (current.aspect || 0.8));
      H = Math.min(H, maxFigureH(220));
      var dpr = window.devicePixelRatio || 1;
      if (cv.width !== Math.round(W * dpr) || cv.height !== Math.round(H * dpr)) {
        cv.width = Math.round(W * dpr);
        cv.height = Math.round(H * dpr);
      }
      cv.style.height = H + "px";
      ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
      ctx.clearRect(0, 0, W, H);

      // Normalised box: x, y in [-1, 1], z in [-ZH, ZH].
      var ZH = 0.72;
      var nx = function (v) { return ((v - md.x0) / (md.x1 - md.x0)) * 2 - 1; };
      var ny = function (v) { return ((v - md.y0) / (md.y1 - md.y0)) * 2 - 1; };
      var nz = function (v) { return (((v - md.z0) / (md.z1 - md.z0)) * 2 - 1) * ZH; };
      var ca = Math.cos(view.az), sa = Math.sin(view.az), ce = Math.cos(view.el), se = Math.sin(view.el);
      // Camera: turn about z, tilt about the screen's x; a gentle perspective for depth.
      var rot = function (x, y, z) {
        var X = x * ca - y * sa, Y = x * sa + y * ca;
        return [X, z * ce + Y * se, Y * ce - z * se];   // screen x, screen up, depth (bigger = farther)
      };
      var DIST = 5.5;
      // Fit the box, with room for the tick labels, in the canvas.
      var pad = { l: 34, r: 34, t: 14, b: 30 };
      var corners = [];
      [-1, 1].forEach(function (x) { [-1, 1].forEach(function (y) { [-ZH, ZH].forEach(function (z) { corners.push(rot(x, y, z)); }); }); });
      var persp = function (r) { var k = DIST / (DIST + r[2]); return [r[0] * k, r[1] * k, r[2]]; };
      var minSX = Infinity, maxSX = -Infinity, minSY = Infinity, maxSY = -Infinity;
      corners.forEach(function (r) { var p = persp(r); minSX = Math.min(minSX, p[0]); maxSX = Math.max(maxSX, p[0]); minSY = Math.min(minSY, p[1]); maxSY = Math.max(maxSY, p[1]); });
      var S = Math.min((W - pad.l - pad.r) / (maxSX - minSX), (H - pad.t - pad.b) / (maxSY - minSY));
      var cx = pad.l + (W - pad.l - pad.r) / 2 - ((minSX + maxSX) / 2) * S;
      var cy = pad.t + (H - pad.t - pad.b) / 2 + ((minSY + maxSY) / 2) * S;
      var P = function (x, y, z) {
        var p = persp(rot(x, y, z));
        return [cx + p[0] * S, cy - p[1] * S, p[2]];
      };
      var line = function (a, b, color, wdt) {
        ctx.beginPath(); ctx.moveTo(a[0], a[1]); ctx.lineTo(b[0], b[1]);
        ctx.strokeStyle = color; ctx.lineWidth = wdt; ctx.stroke();
      };

      // Which walls are at the back: the ones whose outward side faces away from the reader.
      var depthOf = function (x, y, z) { return rot(x, y, z)[2]; };
      var backX = depthOf(-1, 0, 0) > depthOf(1, 0, 0) ? -1 : 1;   // the x wall farther away
      var backY = depthOf(0, -1, 0) > depthOf(0, 1, 0) ? -1 : 1;
      var floorZ = view.el >= 0 ? -ZH : ZH;

      var xt = niceTicks(md.x0, md.x1, 4), yt = niceTicks(md.y0, md.y1, 4), zt = niceTicks(md.z0, md.z1, 4);
      xt = xt.filter(function (t) { return t >= md.x0 - 1e-9 && t <= md.x1 + 1e-9; });
      yt = yt.filter(function (t) { return t >= md.y0 - 1e-9 && t <= md.y1 + 1e-9; });
      zt = zt.filter(function (t) { return t >= md.z0 - 1e-9 && t <= md.z1 + 1e-9; });

      // Back panes: a faint wash and the grid at the ticks, like the paper the graph is drawn on.
      var pane = function (pts) {
        ctx.beginPath();
        pts.forEach(function (p, i) { var q = P(p[0], p[1], p[2]); if (i) ctx.lineTo(q[0], q[1]); else ctx.moveTo(q[0], q[1]); });
        ctx.closePath();
        ctx.fillStyle = c.grid; ctx.globalAlpha = c.dark ? 0.35 : 0.45; ctx.fill(); ctx.globalAlpha = 1;
      };
      pane([[-1, -1, floorZ], [1, -1, floorZ], [1, 1, floorZ], [-1, 1, floorZ]]);
      pane([[backX, -1, -ZH], [backX, 1, -ZH], [backX, 1, ZH], [backX, -1, ZH]]);
      pane([[-1, backY, -ZH], [1, backY, -ZH], [1, backY, ZH], [-1, backY, ZH]]);
      var gridC = c.outline;
      ctx.globalAlpha = 0.55;
      xt.forEach(function (t) {
        var x = nx(t);
        line(P(x, -1, floorZ), P(x, 1, floorZ), gridC, 1);
        line(P(x, backY, -ZH), P(x, backY, ZH), gridC, 1);
      });
      yt.forEach(function (t) {
        var y = ny(t);
        line(P(-1, y, floorZ), P(1, y, floorZ), gridC, 1);
        line(P(backX, y, -ZH), P(backX, y, ZH), gridC, 1);
      });
      zt.forEach(function (t) {
        var z = nz(t);
        line(P(backX, -1, z), P(backX, 1, z), gridC, 1);
        line(P(-1, backY, z), P(1, backY, z), gridC, 1);
      });
      ctx.globalAlpha = 1;

      // The surface, far to near, each cell lit by its normal and coloured by its height.
      var light = (function () { var l = [-0.45, 0.55, 0.7], n = Math.hypot(l[0], l[1], l[2]); return [l[0] / n, l[1] / n, l[2] / n]; })();
      if (md.grid && md.grid.length > 1) {
        var g = md.grid, ni = g.length - 1, nj = g[0].length - 1;
        var pts = [];
        for (var i = 0; i <= ni; i++) {
          pts.push([]);
          for (var j = 0; j <= nj; j++) {
            var zv = g[i][j];
            var X = nx(md.gx[i]), Y = ny(md.gy[j]);
            var Z = isFinite(zv) ? Math.max(-ZH, Math.min(ZH, nz(zv))) : NaN;
            pts[i].push({ w: [X, Y, Z], p: isFinite(Z) ? P(X, Y, Z) : null, z: zv });
          }
        }
        var cells = [];
        for (i = 0; i < ni; i++) {
          for (j = 0; j < nj; j++) {
            var q = [pts[i][j], pts[i + 1][j], pts[i + 1][j + 1], pts[i][j + 1]];
            if (!q[0].p || !q[1].p || !q[2].p || !q[3].p) continue;
            var a = q[0].w, b = q[1].w, d = q[3].w, e = q[2].w;
            var u = [e[0] - a[0], e[1] - a[1], e[2] - a[2]], v = [d[0] - b[0], d[1] - b[1], d[2] - b[2]];
            var nrm = [u[1] * v[2] - u[2] * v[1], u[2] * v[0] - u[0] * v[2], u[0] * v[1] - u[1] * v[0]];
            var nl = Math.hypot(nrm[0], nrm[1], nrm[2]) || 1;
            var zAvg = (q[0].z + q[1].z + q[2].z + q[3].z) / 4;
            cells.push({
              q: q,
              depth: (q[0].p[2] + q[1].p[2] + q[2].p[2] + q[3].p[2]) / 4,
              lit: Math.abs((nrm[0] * light[0] + nrm[1] * light[1] + nrm[2] * light[2]) / nl),
              t: (zAvg - md.cLo) / (md.cHi - md.cLo || 1),
            });
          }
        }
        cells.sort(function (p1, p2) { return p2.depth - p1.depth; });
        var mesh = cells.length <= 3600;
        ctx.lineJoin = "round";
        var sEl = md.surfaceEl;
        var sPaint = paintOf(sEl.id);
        var sRole = roleOf(sEl.id, sEl.role);
        var roleLab = sRole ? toLab(c.series[sRole - 1]) : null;
        ctx.globalAlpha = sPaint.alpha;
        if (sPaint.alpha > 0.01) cells.forEach(function (cell) {
          var lab = roleLab ? [roleLab[0] + (cell.t - 0.5) * 0.12, roleLab[1], roleLab[2]] : rampFn(cell.t);
          // Light shapes the surface without leaving the ramp: lightness moves, hue stays.
          var shade = (cell.lit - 0.6) * (c.dark ? 0.18 : 0.2);
          var col = fromLab([Math.max(0, Math.min(1, lab[0] + shade)), lab[1], lab[2]]);
          ctx.beginPath();
          cell.q.forEach(function (k, n2) { if (n2) ctx.lineTo(k.p[0], k.p[1]); else ctx.moveTo(k.p[0], k.p[1]); });
          ctx.closePath();
          ctx.fillStyle = rgbCss(col);
          ctx.fill();
          // A hairline in a lighter step of the same colour: the mesh reads, the cells don't seam.
          ctx.strokeStyle = mesh ? rgbCss(fromLab([Math.min(1, lab[0] + shade + (c.dark ? 0.1 : 0.07)), lab[1] * 0.8, lab[2] * 0.8])) : rgbCss(col);
          ctx.lineWidth = mesh ? 0.7 : 0.5;
          ctx.stroke();
        });
        ctx.globalAlpha = 1;
      }

      // Curves and points over the surface.
      var font = function (px, weight) { return (weight || "400") + " " + px + "px " + FONT; };
      var hitList = [];
      var curveLabels = [];
      var quiet3 = anyRoles();
      md.curves.forEach(function (cu, idx) {
        var color = colorOfEl(cu.el, c, cu.color || seriesColor(c, idx, quiet3));
        var pt = paintOf(cu.el.id);
        var hidden = looks[cu.el.id] && looks[cu.el.id].hidden;
        var screen = cu.lines.map(function (l) {
          return l.map(function (p) { return p ? P(nx(p[0]), ny(p[1]), nz(p[2])) : null; });
        });
        if (!hidden) hitList.push({ id: cu.el.id, dist: function (x, y) { return polyDist(screen, x, y); } });
        if (pt.alpha < 0.01) return;
        ctx.globalAlpha = pt.alpha;
        ctx.beginPath();
        var last = null;
        screen.forEach(function (l) {
          var pen = false;
          l.forEach(function (q) {
            if (!q) { pen = false; return; }
            if (pen) ctx.lineTo(q[0], q[1]); else ctx.moveTo(q[0], q[1]);
            pen = true;
            last = q;
          });
        });
        ctx.lineWidth = (+cu.el.o.width > 0 ? +cu.el.o.width : 2.5) * pt.width; ctx.lineCap = "round"; ctx.lineJoin = "round"; ctx.strokeStyle = color; ctx.stroke();
        ctx.globalAlpha = 1;
        if (cu.el.o.label && last) curveLabels.push({ text: String(cu.el.o.label), q: last, color: color, alpha: pt.alpha });
      });
      var single = function (t) { return /^[A-Za-zα-ωΑ-Ω]$/.test(t); };
      curveLabels.forEach(function (l) {
        ctx.globalAlpha = l.alpha;
        ctx.font = single(l.text) ? "italic 500 15px Georgia, 'Times New Roman', serif" : font(12, "500");
        ctx.textAlign = "left"; ctx.textBaseline = "alphabetic";
        ctx.lineWidth = 3; ctx.strokeStyle = c.bg; ctx.strokeText(l.text, l.q[0] + 6, l.q[1] - 6);
        ctx.fillStyle = l.color; ctx.fillText(l.text, l.q[0] + 6, l.q[1] - 6);
        ctx.globalAlpha = 1;
      });
      md.points.map(function (p) { return { p: p, q: P(nx(p.x), ny(p.y), nz(p.z)) }; })
        .sort(function (a2, b2) { return b2.q[2] - a2.q[2]; })
        .forEach(function (it) {
          var e = it.p.el;
          var pt = paintOf(e.id);
          if (!(looks[e.id] && looks[e.id].hidden)) {
            hitList.push({ id: e.id, dist: function (x, y) { return Math.hypot(x - it.q[0], y - it.q[1]) - 4; } });
          }
          if (pt.alpha < 0.01) return;
          var col = colorOfEl(e, c, it.p.color || c.fg);
          ctx.globalAlpha = pt.alpha;
          ctx.beginPath(); ctx.arc(it.q[0], it.q[1], 4.5 * pt.width, 0, Math.PI * 2);
          ctx.fillStyle = col; ctx.fill();
          ctx.lineWidth = 2; ctx.strokeStyle = c.bg; ctx.stroke();
          if (it.p.label) {
            var lt = String(it.p.label);
            ctx.font = single(lt) ? "italic 500 14px Georgia, 'Times New Roman', serif" : font(11);
            ctx.textAlign = "left"; ctx.textBaseline = "alphabetic";
            ctx.fillStyle = roleOf(e.id, e.role) ? col : c.fg;
            ctx.fillText(lt, it.q[0] + 8, it.q[1] - 8);
          }
          ctx.globalAlpha = 1;
        });
      hits = hitList;

      // Axes on the floor's front edges and the z axis up the corner at the side.
      var frontX = -backX, frontY = -backY;
      ctx.font = font(11);
      ctx.fillStyle = c.muted;
      var away = function (q, from, by) {
        var dx = q[0] - from[0], dy = q[1] - from[1], n2 = Math.hypot(dx, dy) || 1;
        return [q[0] + (dx / n2) * by, q[1] + (dy / n2) * by];
      };
      var center = P(0, 0, floorZ);
      var tick = function (q, text) {
        var at = away(q, center, 12);
        ctx.textAlign = at[0] < q[0] - 2 ? "right" : at[0] > q[0] + 2 ? "left" : "center";
        ctx.textBaseline = "middle";
        ctx.fillText(text, at[0], at[1]);
      };
      ctx.globalAlpha = 1;
      line(P(-1, frontY, floorZ), P(1, frontY, floorZ), c.muted, 1);
      line(P(frontX, -1, floorZ), P(frontX, 1, floorZ), c.muted, 1);
      xt.forEach(function (t) { tick(P(nx(t), frontY, floorZ), fmt(t)); });
      yt.forEach(function (t) { tick(P(frontX, ny(t), floorZ), fmt(t)); });
      // z: on the vertical edge at the left or right end of the picture, whichever is at the back.
      var zEdges = [[frontX, backY], [backX, frontY]];
      var zEdge = zEdges.map(function (e) { return { e: e, p: P(e[0], e[1], 0) }; })
        .sort(function (a2, b2) { return Math.abs(b2.p[0] - cx) - Math.abs(a2.p[0] - cx); })[0].e;
      line(P(zEdge[0], zEdge[1], -ZH), P(zEdge[0], zEdge[1], ZH), c.muted, 1);
      var zSide = P(zEdge[0], zEdge[1], 0)[0] < cx ? -1 : 1;
      zt.forEach(function (t) {
        var q = P(zEdge[0], zEdge[1], nz(t));
        ctx.textAlign = zSide < 0 ? "right" : "left";
        ctx.textBaseline = "middle";
        ctx.fillText(fmt(t), q[0] + zSide * 8, q[1]);
      });
      // Axis names in text colour, past the ticks.
      ctx.fillStyle = c.fg;
      var name = function (label, q, by) {
        if (!label) return;
        var single = /^[A-Za-z]$/.test(label);
        ctx.font = single ? "italic 500 14px Georgia, 'Times New Roman', serif" : font(12, "500");
        var at = away(q, center, by);
        ctx.textAlign = "center"; ctx.textBaseline = "middle";
        ctx.fillText(label, at[0], at[1]);
      };
      name(md.xs.label != null ? md.xs.label : "x", P(0, frontY, floorZ), 30);
      name(md.ys.label != null ? md.ys.label : "y", P(frontX, 0, floorZ), 30);
      var zTop = P(zEdge[0], zEdge[1], ZH);
      var zl = md.zs.label != null ? md.zs.label : "z";
      ctx.font = /^[A-Za-z]$/.test(zl) ? "italic 500 14px Georgia, 'Times New Roman', serif" : font(12, "500");
      ctx.textAlign = "center"; ctx.textBaseline = "bottom";
      ctx.fillText(zl, zTop[0], zTop[1] - 6);

      // A legend for named curves (two or more), entries shared by group, two rows at most.
      var entries = [], byKey = {};
      md.curves.forEach(function (cu, idx) {
        var o = cu.el.o;
        if (!cu.name || o.legend === false) return;
        var key = o.group != null ? "g:" + o.group : "e:" + cu.el.id;
        if (byKey[key]) return;
        byKey[key] = { name: o.group != null ? o.group : cu.name, color: colorOfEl(cu.el, c, cu.color || seriesColor(c, idx, quiet3)), id: cu.el.id };
        entries.push(byKey[key]);
      });
      if (entries.length > 1 && current.legend !== false) {
        var lg = legendOf(entries, W - 8);
        ctx.font = font(11); ctx.textBaseline = "middle"; ctx.textAlign = "left";
        lg.rows.forEach(function (row, ri) {
          var ly = 10 + ri * 18;
          row.forEach(function (it) {
            var lx = 4 + it.x;
            ctx.globalAlpha = paintOf(it.e.id).alpha;
            line([lx, ly], [lx + 14, ly], it.e.color, 2.5);
            ctx.fillStyle = c.fg;
            ctx.fillText(it.e.name, lx + 20, ly);
            ctx.globalAlpha = 1;
          });
        });
        if (lg.more) {
          var lr = lg.rows[lg.rows.length - 1], li = lr[lr.length - 1];
          ctx.fillStyle = c.muted;
          ctx.fillText("+" + lg.more, li ? 4 + li.x + 20 + ctx.measureText(li.e.name).width + 14 : 4, 10 + (lg.rows.length - 1) * 18);
        }
      }
      figureDrawn();
    }
    var schedule = scheduler(draw);

    // Turning: sideways starts it; then it follows the finger both ways, and coasts a little.
    var spin = { vaz: 0, vel: 0, raf: 0 };
    function coast() {
      spin.raf = 0;
      spin.vaz *= 0.92; spin.vel *= 0.85;
      if (Math.abs(spin.vaz) < 0.0008 && Math.abs(spin.vel) < 0.0008) return;
      view.az += spin.vaz;
      view.el = Math.max(-0.2, Math.min(1.45, view.el + spin.vel));
      draw();
      spin.raf = requestAnimationFrame(coast);
    }
    var lastTap = 0;
    dragger(cv, {
      tap: function (e) {
        var r = cv.getBoundingClientRect();
        tapped(nearestOf(hits, e.clientX - r.left, e.clientY - r.top, 22));
      },
      down: function (e) {
        if (spin.raf) { cancelAnimationFrame(spin.raf); spin.raf = 0; }
        spin.vaz = spin.vel = 0;
        // Twice quickly: back to where it started.
        if (e.timeStamp - lastTap < 320) { view.az = home.az; view.el = home.el; draw(); }
        lastTap = e.timeStamp;
      },
      move: function (e, dx, dy) {
        var k = 3.2 / Math.max(240, cv.clientWidth);
        view.az += dx * k;
        view.el = Math.max(-0.2, Math.min(1.45, view.el + dy * k));
        spin.vaz = dx * k; spin.vel = dy * k;
        schedule();
      },
      up: function (e, cancelled) {
        if (!cancelled && !spin.raf && (Math.abs(spin.vaz) > 0.002 || Math.abs(spin.vel) > 0.002)) {
          spin.raf = requestAnimationFrame(coast);
        }
      },
    });

    var fig = {
      elements: function () { if (!cache) cache = model(); return cache.els; },
      truncated: function () { return cache ? cache.cut : 0; },
      paint: draw,
      redraw: schedule,
    };
    figures.push(fig);
    var ro = onWidth(el, schedule);
    onTheme(schedule);
    draw();
    return {
      update: function (partial) {
        current = Object.assign({}, current, partial || {});
        cache = null;
        schedule();
      },
      destroy: function () {
        if (ro) ro.disconnect();
        el.innerHTML = "";
        var i = figures.indexOf(fig);
        if (i >= 0) figures.splice(i, 1);
      },
    };
  }

  // ---- Controls ---------------------------------------------------------------------

  /**
   * Typeset $…$ and $$…$$ in an element. KaTeX's own string renderer, not its auto-render: that
   * one refuses a page without a doctype (quirks mode), which many figures are. Before KaTeX
   * has loaded (it comes after the page's scripts) the element waits for it.
   */
  var mathWaiting = [];
  function math(el) {
    el = el || document.body;
    if (!root.katex || typeof root.katex.renderToString !== "function") {
      if (mathWaiting.indexOf(el) < 0) mathWaiting.push(el);
      return;
    }
    var walk = document.createTreeWalker(el, 4 /* text */, null);
    var nodes = [];
    while (walk.nextNode()) {
      var n = walk.currentNode;
      if (n.nodeValue.indexOf("$") < 0) continue;
      if (n.parentNode && n.parentNode.closest && n.parentNode.closest("script, style, textarea, code, pre, .katex")) continue;
      nodes.push(n);
    }
    nodes.forEach(function (n) {
      var src = n.nodeValue, out = "", i = 0, any = false;
      var re = /\$\$([\s\S]+?)\$\$|\$([^$\n]+?)\$/g, m;
      while ((m = re.exec(src))) {
        out += esc(src.slice(i, m.index));
        try {
          out += root.katex.renderToString(m[1] != null ? m[1] : m[2], { displayMode: m[1] != null, throwOnError: false });
          any = true;
        } catch (e) { out += esc(m[0]); }
        i = m.index + m[0].length;
      }
      if (!any) return;
      out += esc(src.slice(i));
      var span = document.createElement("span");
      span.innerHTML = out;
      n.parentNode.replaceChild(span, n);
    });
  }
  function mathLater() {
    var list = mathWaiting;
    mathWaiting = [];
    if (root.katex) list.forEach(function (el) { if (el.isConnected) math(el); });
    else mathWaiting = list;
  }
  try {
    document.addEventListener("DOMContentLoaded", mathLater);
    root.addEventListener("load", mathLater);
  } catch (e) { /* no DOM */ }

  /**
   * In the chat nothing of a figure's own text comes after its controls: what it has to say
   * belongs in the reply. Such paragraphs are hidden (figures under the controls stay).
   */
  function hideTextAfterControls() {
    if (HOST !== "frame" || !document.body) return;
    var all = document.querySelectorAll(".art-controls");
    if (!all.length) return;
    var node = all[all.length - 1];
    while (node.parentNode && node.parentNode !== document.body) node = node.parentNode;
    for (var sib = node.nextElementSibling; sib; sib = sib.nextElementSibling) {
      if (/^(SCRIPT|STYLE|LINK|TEMPLATE)$/.test(sib.tagName)) continue;
      if (sib.querySelector && sib.querySelector("svg, canvas, iframe, img, .ink-plot, .ink-plot3d, .art-controls")) continue;
      if (/^(SVG|CANVAS|IFRAME|IMG)$/i.test(sib.tagName)) continue;
      if ((sib.textContent || "").trim()) sib.style.display = "none";
    }
  }
  try {
    document.addEventListener("DOMContentLoaded", hideTextAfterControls);
    root.addEventListener("load", hideTextAfterControls);
  } catch (e) { /* no DOM */ }

  /** Every control on the page (Ink.sliders may be called more than once), for the app. */
  var allControls = [];
  var controlSetters = {};
  var sendControls = null;
  function announceControls() {
    if (sendControls) return;
    sendControls = setTimeout(function () {
      sendControls = null;
      hostSend({ type: "controls", controls: allControls.map(function (c) { return c.spec(); }) });
    }, 0);
  }
  onHost(function (msg) {
    if (msg.type === "set" && controlSetters[msg.id]) controlSetters[msg.id](msg.value);
    // The app (re)attached, e.g. the chat scrolled this figure into view: say what there is.
    if (msg.type === "hello" && allControls.length) announceControls();
  });

  function sliders(target, controls, onChange) {
    var el = resolve(target);
    if (!el) throw new Error("Ink.sliders: no element " + target);
    var values = {};
    var inputs = {};
    var rows = {};
    function changed(id) { if (onChange) onChange(values, id); }
    controls = controls || [];

    if (HOST === "app") {
      // The app draws them: this page keeps the values and hears the changes.
      el.innerHTML = "";
      el.style.display = "none";
      controls.forEach(function (c) {
        if (!c || c.id == null) return;
        var id = String(c.id);
        var type = c.type === "toggle" || c.type === "select" ? c.type : "range";
        if (type === "toggle") values[id] = !!c.value;
        else if (type === "select") {
          var first = (c.options || [])[0];
          values[id] = String(c.value != null ? c.value : (first && typeof first === "object" ? first.value : first));
        } else values[id] = c.value != null ? +c.value : (c.min != null ? +c.min : 0);
        var entry = {
          spec: function () {
            var s = { id: id, type: type, label: c.label == null ? id : String(c.label), value: values[id] };
            if (type === "range") { s.min = c.min != null ? +c.min : 0; s.max = c.max != null ? +c.max : 1; if (c.step != null) s.step = +c.step; }
            if (type === "select") s.options = (c.options || []).map(function (o) { return typeof o === "object" ? { value: String(o.value), label: String(o.label != null ? o.label : o.value) } : String(o); });
            return s;
          },
        };
        allControls.push(entry);
        controlSetters[id] = function (v) {
          values[id] = type === "toggle" ? (v === true || v === "true") : type === "select" ? String(v) : +v;
          userChanged(id);
          changed(id);
        };
        controlsById[id] = {
          type: type, min: c.min != null ? +c.min : 0, max: c.max != null ? +c.max : 1,
          options: (c.options || []).map(function (o) { return typeof o === "object" ? String(o.value) : String(o); }),
          spec: entry.spec,
          get: function () { return values[id]; },
          apply: function (v) {
            values[id] = type === "toggle" ? !!v : type === "select" ? String(v) : +v;
            hostSend({ type: "value", id: id, value: values[id] });
            changed(id);
          },
        };
        inputs[id] = {
          set: function (v) {
            values[id] = type === "toggle" ? !!v : type === "select" ? String(v) : +v;
            hostSend({ type: "value", id: id, value: values[id] });
          },
        };
      });
      announceControls();
      return {
        values: values,
        set: function (id, v) { if (inputs[id]) { inputs[id].set(v); changed(id); } },
      };
    }

    el.className = (el.className ? el.className + " " : "") + "art-controls";
    el.innerHTML = "";
    // In the chat a slider is dragged sideways: the chat's panel must not take that drag.
    if (HOST === "frame") el.addEventListener("pointerdown", function () { hostSend({ type: "grab" }); });
    controls.forEach(function (c) {
      var wrap = document.createElement("div");
      wrap.className = "art-control";
      var label = document.createElement("label");
      label.textContent = c.label == null ? c.id : c.label;
      if (c && c.id != null) rows[c.id] = wrap;
      var input;
      if (c.type === "toggle") {
        wrap.className += " art-control--toggle";
        input = document.createElement("button");
        input.type = "button";
        input.className = "art-switch";
        values[c.id] = !!c.value;
        var paint = function () { input.setAttribute("aria-pressed", String(values[c.id])); };
        input.addEventListener("click", function () { values[c.id] = !values[c.id]; paint(); userChanged(String(c.id)); changed(c.id); });
        paint();
        inputs[c.id] = { set: function (v) { values[c.id] = !!v; paint(); } };
      } else if (c.type === "select" && HOST === "frame") {
        // In the chat: a tonal pill with the choice and a chevron; the app's menu opens under it.
        wrap.className += " art-control--select";
        var opts = (c.options || []).map(function (o) {
          return typeof o === "object" ? { value: String(o.value), label: String(o.label != null ? o.label : o.value) }
            : { value: String(o), label: String(o) };
        });
        input = document.createElement("button");
        input.type = "button";
        input.className = "art-select";
        var text = document.createElement("span");
        input.appendChild(text);
        input.insertAdjacentHTML("beforeend",
          '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M7 10l5 5 5-5z"/></svg>');
        var show = function () {
          var at = opts.filter(function (o) { return o.value === values[c.id]; })[0];
          text.textContent = at ? at.label : values[c.id];
          math(text);
        };
        values[c.id] = String(c.value != null ? c.value : (opts[0] ? opts[0].value : ""));
        show();
        input.addEventListener("click", function () {
          var r = input.getBoundingClientRect();
          hostSend({ type: "menu", id: String(c.id), options: opts, value: values[c.id],
            x: r.left, y: r.bottom, w: r.width });
        });
        inputs[c.id] = { set: function (v) { values[c.id] = String(v); show(); } };
      } else if (c.type === "select") {
        wrap.className += " art-control--select";
        input = document.createElement("select");
        (c.options || []).forEach(function (opt) {
          var o = document.createElement("option");
          o.value = String(typeof opt === "object" ? opt.value : opt);
          o.textContent = typeof opt === "object" ? opt.label : String(opt);
          input.appendChild(o);
        });
        input.value = String(c.value != null ? c.value : (c.options || [])[0]);
        values[c.id] = input.value;
        input.addEventListener("change", function () { values[c.id] = input.value; userChanged(String(c.id)); changed(c.id); });
        inputs[c.id] = { set: function (v) { input.value = String(v); values[c.id] = input.value; } };
      } else {
        input = document.createElement("input");
        input.type = "range";
        input.min = c.min != null ? c.min : 0;
        input.max = c.max != null ? c.max : 1;
        input.step = c.step != null ? c.step : (input.max - input.min) / 100;
        input.value = c.value != null ? c.value : input.min;
        values[c.id] = +input.value;
        var out = document.createElement("span");
        out.className = "art-value";
        out.textContent = fmt(values[c.id]);
        var fill = function () {
          var t = (input.value - input.min) / ((input.max - input.min) || 1);
          input.style.setProperty("--fill", (t * 100).toFixed(1) + "%");
        };
        input.addEventListener("input", function () { values[c.id] = +input.value; out.textContent = fmt(values[c.id]); fill(); userChanged(String(c.id)); changed(c.id); });
        inputs[c.id] = { set: function (v) { input.value = v; values[c.id] = +input.value; out.textContent = fmt(values[c.id]); fill(); } };
        fill();
        wrap.className += " art-control--range";
        wrap.appendChild(label);
        wrap.appendChild(input);
        wrap.appendChild(out);
        el.appendChild(wrap);
        return;
      }
      wrap.appendChild(label);
      wrap.appendChild(input);
      el.appendChild(wrap);
    });
    // The chat's answer to a dropdown's menu (the user's choice), and the agent's commands.
    controls.forEach(function (c) {
      if (c && c.id != null && inputs[c.id]) {
        var id = String(c.id);
        controlSetters[c.id] = function (v) { inputs[c.id].set(v); userChanged(id); changed(c.id); };
        var type = c.type === "toggle" || c.type === "select" ? c.type : "range";
        controlsById[id] = {
          type: type, row: rows[c.id],
          min: c.min != null ? +c.min : 0, max: c.max != null ? +c.max : 1,
          options: (c.options || []).map(function (o) { return typeof o === "object" ? String(o.value) : String(o); }),
          spec: function () {
            var s = { id: id, type: type, label: c.label == null ? id : String(c.label) };
            if (type === "range") { s.min = c.min != null ? +c.min : 0; s.max = c.max != null ? +c.max : 1; if (c.step != null) s.step = +c.step; }
            if (type === "select") s.options = controlsById[id].options;
            return s;
          },
          get: function () { return values[c.id]; },
          apply: function (v) { inputs[c.id].set(v); changed(c.id); },
        };
      }
    });
    math(el);
    hideTextAfterControls();
    announceScene();
    return {
      values: values,
      set: function (id, v) { if (inputs[id]) { inputs[id].set(v); changed(id); } },
    };
  }

  root.Ink = {
    plot: plot, plot3d: plot3d, sliders: sliders, colors: colors, ramp: ramp, onTheme: onTheme, math: math,
    fmt: fmt, niceTicks: niceTicks,
    command: command, scene: sceneOf,
    host: HOST, debate: DEBATE,
    _receive: receive,
    _plotSvg: plotSvg,
  };
})(typeof window !== "undefined" ? window : globalThis);
