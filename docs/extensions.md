# Extensions

An extension adds things Inkside can do in the world outside the notebook: switch a lamp,
start a timer somewhere, post a note to another service. Once installed, its actions are
available in two ways:

- **The magic button.** Draw what the extension says it listens for (for a light: a little
  bulb and "red 40%"), circle it with the lasso, and press the magic button or shake the
  selection.
- **The agent.** In a chat, ask for it ("make the light orange"). The agent sees the
  installed extensions as tools.

Extensions are separate from Inkside: each is its own small package, written and versioned
on its own, and installed into the app.

## Where an extension runs

On the tablet. Its settings (API keys and the like) are stored in the app's private files
and never leave the device. The computer only learns what the extension offers (names,
descriptions, argument schemas) so that the magic button's reader and the agent can choose
an action; the tablet then runs it.

A script can reach the network only through `inkside.http`, and only the hosts its manifest
lists. Of the device it can use only what its manifest's `permissions` name (the calendar,
reminders, alarms, the workspace's files). It cannot read the canvas or other extensions' settings,
nor files unless it asks for `files`.

With several devices on one computer, the agent's calls run on the device the chat message
came from; the magic button always runs on the device it was pressed on.

A call from the chat does not depend on the app being open in front: it also comes down the
chat's own reply stream, so a message from the Quick chat popup runs it with the app closed.
When no device can be reached, the computer keeps the call (for a day) and sends it again as
soon as Inkside connects; the agent says it is queued, and the app shows what came of it once
it ran. Each call runs once, however often it arrives.

### With the screen off and Inkside closed

Every action works without the app's window: a double tap with the smartpen, or the magic button
pressed just before the screen went off, runs it all the same. While something runs, a foreground
service keeps the app awake and its network on (`KeepRunning`; its notification only shows when it
takes over ten seconds). What Android has to allow for that is asked for while the app is in front,
each thing once: the extensions' permissions, "Display over other apps", and running in the
background (battery: unrestricted). Without the last one it works too, but what plays starts about
five seconds later. A permission that is missing after all makes the action fail at once, saying which,
with a notification that opens the app to allow it. What needs the window waits for it: handwriting
(`inkside.ink.append`) goes into its document when the app is next opened. What needs the user (a
sign-in only a fingerprint or a login gets through) leaves a notification; an action asked for with
the pen is kept for a day and runs once they have signed in.

## Installing

- In the app: **Settings → Extensions → Install an extension**, and pick the `.inkext` file.
- From the explorer: tap an `.inkext` file in the workspace (say, in Shared).
- Over adb: push the package into the app's own folder and restart the app.

  ```sh
  adb push my-extension.inkext /sdcard/Android/data/me.hapke.inkside/files/extensions/
  # optional: its settings, as {"key": "value"} by the manifest's setting keys
  adb push my.settings.json /sdcard/Android/data/me.hapke.inkside/files/extensions/<id>.settings.json
  ```

Installing a package with the id of one already installed replaces it and keeps its settings.
Tap an extension under Settings → Extensions to fill in its settings or remove it.
The switch beside it turns it off and on again: turned off, it stays installed (settings, saved
login and all, also when a newer package of it is installed), but the agent and the magic button
don't see it, its `context` and `chat` actions and its alarms don't run, and its full-screen
prompts still waiting are dropped. Its reminders stay.

## The package

A zip (named `*.inkext` by convention) with two files, and optionally a folder `sounds/` of sound files
(`.mp3`, `.ogg`, `.opus`, `.m4a`, `.aac`, `.wav`, `.flac`, at most 200 MB each) for `inkside.sound`. A folder `paper/` may hold
printable paper as PDFs the app itself uses: the NeoPen extension brings `paper/ncode.pdf`, the Ncode dot
patterns for Inkside's NeoPen documents (see "The Neo smartpen" below).

### manifest.json

```json
{
  "id": "govee-light",
  "name": "Govee Light",
  "version": "1.0.0",
  "description": "Turns a Govee smart light on or off and sets its colour and brightness.",
  "hosts": ["openapi.api.govee.com"],
  "settings": [
    { "key": "apiKey", "label": "Govee API key", "hint": "where to find it", "secret": true },
    { "key": "room", "label": "Room", "optional": true }
  ],
  "magic": "A small drawing of a light bulb with a colour name or a brightness beside it.",
  "actions": [
    {
      "name": "set_light",
      "description": "Set the light. Give only what was asked for…",
      "parameters": {
        "type": "object",
        "properties": { "brightness": { "type": "integer", "minimum": 1, "maximum": 100 } }
      }
    }
  ]
}
```

| Field | Meaning |
| --- | --- |
| `id` | Lowercase letters, digits, `-`, `.`, `_`. Names the extension everywhere. |
| `hosts` | The only hosts `inkside.http` may reach. `*.example.com` takes subdomains too. `setting:url` stands for the host in the setting `url`: a server of the user's own, whose address they enter. |
| `permissions` | What of the device the script uses: `calendar` (`inkside.calendar`), `reminders` (`inkside.reminders`), `alarms` (`inkside.alarms`), `files` (`inkside.files`: read the open workspace's folders and PDFs), `ink` (`inkside.ink`: write handwriting into a PDF document of the workspace), `speak` (`inkside.speak`: say a text aloud), `takeover` (`inkside.takeover`: a full-screen prompt over everything; needs "Display over other apps"), `sound` (`inkside.sound`: play a sound the package brings along). The app asks the user for the matching system permission on first use (`files` needs none). |
| `apps` | Content-provider authorities of other apps on the device the script may call with `inkside.app.call` (a companion app that has something to hand over). The app must be visible to Inkside: it declares a receiver with the action `me.hapke.inkside.action.EXTENSION_APP` (Android's package visibility), and its provider decides who may ask. |
| `chat` | Optional: the name of a quick action without arguments that the app runs when you send a message in a chat, before it goes (say, a companion app's new handwriting is written to a document). What its `message` says goes to the agent after the message, as a note; an empty message says nothing. Not a scan: it runs only then, one extension after the other, a few seconds at most. |
| `commands` | Optional: words that, written (or dictated) as a whole chat message, run an action without arguments right on the device instead of going to the chat: `[{ "say": ["noise", "white noise"], "action": "start" }, { "say": ["stop"], "action": "stop", "when": "playing" }]`. Case, spaces and punctuation around the word don't matter. A word may have a number slot: `"meditation {minutes} min"` matches "Meditation 20 min" and runs the action with `{ "minutes": 20 }` (digits only, at most four). `{*name}` is a text slot (at most four words, 30 characters): `"play {*name}"`. No model reads it, so it is instant; what the action's `message` says is shown. `"when": "playing"`: only while the extension's sound plays (otherwise the message is an ordinary one). Written by hand (the magic button, the pen), such a word goes to whichever extension's sound plays, and pauses another app's music when none does. Works in the chat, the mini chat and the Quick chat. |
| `context` | Optional: the name of an action without arguments whose `message` says what there is to choose from right now ("Known projects: a, b, c"). The app runs it now and then and passes the text to the magic button's reader and the agent, next to the extension's description. |
| `settings` | Fields the user fills in. `secret` hides the text; `optional` ones may stay empty. An action is not run while a required one is empty. With `"slider": { "min": 0.6, "max": 6, "step": 0.1, "default": 2.2, "unit": "pt" }` it is a slider instead of a text field; the script gets the number as text, and an empty text while it was never moved (so make it `optional` and know the default). |
| `signin` | Optional: a sign-in button in the extension's settings, for services you log in to on a web page (single sign-on, two-factor) instead of with an API key, and optionally a login to save, locked by the fingerprint, which the app then fills in there. See below. |
| `magic` | In plain words, what handwriting should trigger this extension. Describe the drawing and what is written beside it. |
| `actions` | What it can do. An action with `"now": true` only runs right away: a call the computer had to hold back because the device was away is not run when the device comes back (a sound would start hours later), it fails with a note instead. `description` and `parameters` (a JSON schema) are what the model reads to fill in the arguments, so say how words map to values. An action with `"page": true` works on what is on the page (say, a list ticked by hand): the magic button then also sends a picture of the whole page the circled writing is on, and the reader fills the arguments from it. Not sent while page viewing is off (Settings → AI). |

### main.js

Plain JavaScript; it registers a function for each action in the manifest.

```js
inkside.action("set_light", async function (args, ctx) {
  var res = await inkside.http({
    url: "https://openapi.api.govee.com/…",
    method: "POST",
    headers: { "Content-Type": "application/json", "Govee-API-Key": ctx.settings.apiKey },
    body: JSON.stringify({ … }),
  });
  if (res.status !== 200) throw new Error("the light did not answer");
  return { message: "Light on: 40%", data: { brightness: 40 } };
});
```

- `inkside.action(name, fn)`: `fn(args, ctx)` gets the arguments and `ctx.settings`. Return
  `{ message, data }` (or just a string): `message` is shown to the user and told to the
  agent, `data` is extra detail for the agent. Pictures in `data.images`
  (`[{ type: "image/png", base64 }]`, at most 4, e.g. a page of handwriting drawn on a canvas)
  reach the agent as images it looks at, not as text. Throw an `Error` to report a failure; its
  message is shown. When the magic button ran the action, `data.write` (text, may have
  several lines) is also written on the page, right of the circled writing.
- `inkside.http({ url, method, headers, body, cookies })` resolves to `{ status, body }` (the
  body as text). Redirects are not followed. With `cookies: true` the request carries the
  cookies Inkside's browser keeps for that URL, i.e. those from the extension's sign-in page
  (see below), so a page behind the service's login can be read. Instead of `body`,
  `multipart: [{ name, value } | { name, filename, type, base64 }]` sends a
  `multipart/form-data` form, files given as base64 (e.g. from `inkside.files.pdf`).
  The answer also has `type` (Content-Type), and `disposition` and `location` when the
  server sent them. With `base64: true` it has `base64` (the body as it came, up to 25 MB,
  e.g. a PDF to save with `inkside.files.write`) and `size` instead of `body`.
- `inkside.files.list(path)` resolves to `{ path, items: [{ name, path, type: "dir" | "file",
  size }] }`, a folder of the open workspace (`""` for its root, `"lang/Abgabe_Wo-07"` as the
  explorer shows it). `inkside.files.pdf(path)` resolves to `{ name, path, size, inked, base64 }`:
  the PDF with the handwriting, text boxes and images on it drawn onto its pages, as
  Download with "Include handwriting" makes it (`inked` false: it had none, so as it is). It
  fails rather than give a PDF without handwriting that could not be drawn.
  `inkside.files.read(path)` resolves to `{ name, path, size, exists, text, base64 }`: a file
  of the workspace as it is, `text` as UTF-8 (a Markdown list, say); a file that is not there
  gives `exists: false` and empty `text`.
  `inkside.files.write(path, base64, { unique })` writes a file into the workspace (folders
  are made as needed) and resolves to `{ path, size }`; with `unique` a file of that name
  stays and the new one becomes `name (2).pdf`. `inkside.files.where()` resolves to
  `{ document, project }`: the file open in the app and the project (course folder) open,
  each `null` when there is none (also when the app is closed). For an action asked for with the
  smartpen, `document` is the one the printout belongs to. Hidden names (chats, the app's state) are
  refused. All need the permission `files`; none needs the app open.
- `inkside.calendar.list()` resolves to the calendars events can be added to:
  `[{ id, name, account, primary, events, default }]`. `inkside.calendar.add({ title, start, end, location,
  notes, calendar, reminderMinutes })` adds an event and resolves to `{ id, calendar, account, allDay }`.
  `start` and `end` are local: `"2026-11-13"` for whole days (`end` is then the last day),
  `"2026-11-13T14:30"` for a time (`end` defaults to an hour later). `calendar` picks one by
  part of its name or account; without it the `default` one: the primary calendar of the
  account in use (most events in the months around today), not just the first primary one, which with
  several Google accounts on a device was often an account nobody looks at.
- `inkside.reminders.add({ title, text, repeatMinutes, button })` shows a notification with
  one button (`"Done"` unless given). Until the button is pressed it comes back every
  `repeatMinutes` (300 unless given), also after it was swiped away, after a restart of the
  device and while the app is closed. `inkside.reminders.list()` resolves to this
  extension's reminders (`{ id, title, text, created, repeatMinutes, next, done }`, open ones
  first), `inkside.reminders.done(id)` ticks one off, `inkside.reminders.remove(id)` forgets it.
- `inkside.alarms.set({ at, action, args, title, quiet })` runs one of the extension's own actions
  once, at a time: `at` is `"07:00"` (the next time it is 07:00), `"2026-11-25T07:00"` (local)
  or epoch milliseconds. It is exact like an alarm clock (it shows as the next alarm in the
  status bar) and runs while the app is closed and after a restart of the device; one missed
  while the device was off runs if it is at most 30 minutes late. The action gets `args` and
  the extension's settings as always, and what it answers is shown as a notification titled
  `title`; with `quiet: true` only a failure is shown (for one step of a chain of alarms,
  where each step sets the next); with `hidden: true` it is not shown as the next alarm in the status bar
  (a surprise stays one). Resolves to `{ id, at, time, action, args, title }` (`time` in words: "07:00
  tomorrow"). `inkside.alarms.list()` resolves to this extension's pending alarms, soonest
  first; `inkside.alarms.cancel(id)` takes one back.
- `inkside.app.call(authority, method, arg)` asks a companion app's content provider
  (`ContentResolver.call`, authority listed under `apps`) and resolves to the JSON the provider
  answers in its `"json"` result; it fails when the app is not installed or refuses.
- `inkside.media.browse({ app, parent })` and `inkside.media.play({ app, id })` (permission `media`) reach a
  music app through its media browser service; `app` must be one of the manifest's `players` (package
  names). `browse` resolves to the children of `parent` (the root without one) as `[{ id, title, playable,
  browsable }]`, `play` starts an item and resolves to `{ playing }`.
- `inkside.ink.append({ document, strokes, scale, newPage })` (permission `ink`) writes handwriting as
  strokes into the workspace PDF `document` (`"Notes/pen.pdf"`): into the page on screen when it is
  the open document, else into its saved ink. `strokes` is `[[[x, y], …], …]` in millimetres on
  paper, y down; `scale` 1 keeps the size it had on paper. It lands below the lowest ink of the
  document (on the next page when it does not fit, adding the page) in the pen colour of the
  document, as one step of undo, and resolves to `{ document, page, strokes }`. With
  `newPage: true` it goes at the top of a page added after the document's last one instead
  (a blank note of the app's own grows by a page, as when a page is added in it). It throws when
  nothing could be written, so the extension keeps what it has. With the app closed it resolves to
  `{ document, strokes, waiting: true }`, and the handwriting goes in when the app is next opened.
- `inkside.takeover.show({ title, text, hint, button, min, after, labels })` (permission `takeover`) puts a
  full-screen text entry over everything on the device at once (after one already open): `title` big,
  `text` under it, a field with `hint`, and the `button` to confirm, which works only once at least `min`
  characters are written. It cannot be closed: back, home and the recent apps leave it in place, and it
  comes back after a restart of the device or the app. Calls come first: while the phone rings or a call
  (also an internet call) is on it steps aside, and its two buttons (`labels.emergency`, dialer with 112;
  `labels.phone`, dialer) open the dialer and step aside for a minute, longer once a call is made. It is
  not shown over the lock screen. Once confirmed, the text is copied to the clipboard and shown with
  `after`, a Copy (`labels.copy`) and a Close button (`labels.close`), and it stays in a notification
  whose button copies it again. Resolves to `{ id, title, state }`; `inkside.takeover.list()` resolves to
  this extension's prompts, newest first (`state` `waiting` | `shown` | `done`, with `answer` and `done`).
  There is no way for a script to take one back once it is shown.
- `inkside.sound.play({ file, loop, title, volume })` (permission `sound`) plays `sounds/<file>` of the
  package, over and over with `loop: true`, at `volume` 0–1 (1 unless given). It plays on with the app
  closed and the screen off, with a notification titled `title` (the extension's name unless given) and a
  Stop button. One sound at a time for the whole app: a new one takes the place of the one playing. Another
  app taking the audio for good (music, a video) ends it; a call pauses it and it goes on afterwards. It
  starts with the app closed and the screen off too; then Android may give it no audio focus, and it
  pauses other music itself, waits for calls and ends when another app starts to play. Resolves to
  `{ playing, file, title, loop }`, with `loading: true` when it starts only in a few seconds.
  Instead of `file`, `url` plays a recording that lives online: https, on one of the manifest's `hosts`,
  its path ending in a sound file name. It is first loaded whole into the app's cache (up to 200 MB; the
  four most recently used stay there), so a weak network doesn't break it off; meanwhile the answer and
  `status()` say `loading: true` and the notification says "Loading". `gap: { at, ms }` (milliseconds)
  puts a silence of `ms` (at most 3 hours) into the sound at `at`, say to stretch a guided meditation to
  a longer session in the pause where the speaker leaves you alone; a call during it doesn't add to it.
  `before` / `after` name sounds of the package (`sounds/`) played once right before and right after
  it, say a bell at the start and at the end of a meditation (with a `url`, `before` plays once it is
  loaded, right before it; one that cannot be played is left out). Instead of `file` or `url`,
  `silence: ms` (1 s to 3 hours) makes the sound itself that much silence: with `before` and `after`
  a timed sit between two bells. The device sleeps through it as through a `gap`.
  `inkside.sound.stop()` ends this extension's sound and resolves to `{ stopped }` (false: none played);
  `inkside.sound.status()` resolves to `{ playing, file, title, loop, since }`.
- `inkside.speak({ text, lang })` (permission `speak`) says `text` with the device's text-to-speech, also
  with the app closed and the screen off; `lang` is a tag like `"de-AT"` (the device's language unless
  given). When the device has no voice for it, the linked computer makes the speech (voice mode's voice).
  Resolves to `{ speaking }` once it has started; an error when neither can say it. An extension with the id `ask` and an action
  `answer` gets its `answer` argument written by the computer: the magic reader only reads the
  `question` (`host/src/ask.mjs`).
- `inkside.store.get(key)` resolves to the value the extension kept under `key` (`null` when none),
  `inkside.store.set(key, value)` keeps one (anything JSON holds, up to 64 kB; `null` forgets it), for
  what a script must remember between runs (it may be started afresh at any time). On this device
  only, not synced; no permission needed. At most 100 keys.
- `inkside.log(…)` writes to logcat under the tag `InksideExt`.

An action has 40 seconds to finish.

### Signing in

```json
"signin": {
  "label": "Sign in to TUWEL",
  "url": "https://tuwel.tuwien.ac.at/admin/tool/mobile/launch.php?service=moodle_mobile_app&passport={state}&urlscheme=moodlemobile",
  "callback": "moodlemobile://",
  "action": "signin"
}
```

The button opens `url` (https; `{state}` becomes a random value) in a full-screen browser
page in the app, where the user logs in as on the website; cookies are kept as in a browser.
When the page is sent to an address starting with `callback` (not http or https), the page
closes and the extension's `action` runs with `{ url, state }`: the address that was caught
and the value put into the first one. It checks them (say, a signature over the state) and
returns the settings to keep as `data.settings`, e.g. `{ message: "Signed in as …", data:
{ settings: { token: "…" } } }`. Only keys declared under `settings` are kept. This action
also runs while required settings are still empty and need not be listed under `actions`;
the agent and the magic button get it as a request to sign in again (below), never with an
address of their own.

#### A saved login (fingerprint)

Where the login page always asks for the same things (user name, password, a code from an
authenticator app), the manifest can say so, and the user may save them on the device:

```json
"signin": {
  …,
  "login": {
    "label": "TU Wien login",
    "fields": [
      { "key": "username", "label": "Username" },
      { "key": "password", "label": "Password", "secret": true },
      { "key": "totp", "label": "2FA secret", "hint": "otpauth://totp/… or the Base32 secret", "totp": true }
    ],
    "pages": [
      { "url": "https://idp.example.org/login",
        "fill": { "#username": "username", "#password": "password", "#totp": "totp" },
        "submit": "#loginbutton" }
    ]
  }
}
```

The extension's settings then show *Save login*: the user enters the fields once, touches the
fingerprint sensor (or enters the screen lock), and they are encrypted with a key in the Android
Keystore that only works right after such a touch, kept on this device only (not synced, not
backed up). A field with `totp` takes the secret of a time-based code (RFC 6238, as Aegis or
Google Authenticator have it: Base32 or an `otpauth://totp/` address with its algorithm, digits
and period); the dialog shows the code it makes now, to compare with the app.

In the sign-in browser, and when the sign-in is renewed in the background, a page whose address
(without query) starts with a `pages[].url` (https) gets the fingerprint prompt; then each CSS
selector in `fill` gets its field's value (a `totp` field the current code, never one that is
about to run out or was just used), and the `submit` button is pressed (the fields' form is sent
when there is none). If the page comes back, it is filled once more, then left to the user. The
values never reach the extension's script or the computer, and nothing else is filled in.

When a sign-in runs out (some services hand out sign-ins that last minutes), an action throws
an error with `signin: true`:

```js
var e = new Error("The sign-in ran out: Settings → Extensions → TUWEL → Sign in to TUWEL");
e.signin = true;
throw e;
```

The app then signs in again in the background: the same page, without a window, getting
through only if the service or its login page still knows the user from the cookies of an
earlier sign-in. If it reaches the callback, the sign-in action keeps the new settings and
the action runs once more.

If a page waits for the user (the service's session ended, its login page wants the login),
an action the user or the agent asked for (the chat, the magic button) does not fail: it
waits, and the app asks the user to sign in. The sign-in page opens by itself when the app is
in front; when Inkside is in use otherwise (the Quick chat) the app comes to the front with
it; else a notification "*Extension*: sign in to go on" opens it. With a saved login the
fingerprint prompt comes up on the login page and the login is filled in; without one the
user logs in there. Once the callback is reached, the action runs once more and its answer
goes to whoever asked. After 3 minutes without a sign-in, or when the page is closed, the
action fails with a message saying to sign in again in the settings. Several actions waiting
for one extension share one sign-in. Actions the app runs by itself (`context`, `chat`) never
ask; they renew with the saved login only while the app is in front, and otherwise fail.
A call from the computer's agent that waits for the user tells the computer every 25 seconds
that it is under way (`POST /extensions/progress`), which then waits for it up to 5 minutes
instead of 45 seconds.

An extension that is not signed in at all (a required setting the sign-in fills is empty) is
signed in the same way before an action the user asked for runs.

The agent (and the magic button) may also ask for the sign-in itself: the extension's sign-in
action is offered with the other actions (no arguments; whatever the manifest lists under that
name is replaced). It renews the sign-in as above, asking the user if need be, and answers
"Signed in to *Extension* again" or why not; never the settings the sign-in action kept.

## The Neo smartpen (NeoPen)

The one way the Neo smartpen is used in Inkside, done by the app itself (`NeoPen`), switched on by
the NeoPen extension (`~/Projects/inkside-neopen`, id `neopen`; it brings the patterns and names the
NeoPen app's provider under `apps`):

- **New PDF** has a NeoPen switch; on, it asks for the number of pages (1–50). The document is an
  ordinary one; besides, a printable A4 PDF goes to Downloads/Inkside/NeoPen: each page carries one
  of the 50 Ncode patterns (NeoLAB's free "Plain" paper, A1–A50) in black toner, the first page the
  document's name and path at the top left and a small circle to tap, every page a footer.
- **⋮ → Document → Print for NeoPen** (and the explorer's menu of a PDF) does the same for a
  document there is already: its pages (handwriting included) fitted onto A4 in colour toner
  (C, M, Y only, which the pen's camera does not see), the pattern over them. Printing a document
  again gives it the same patterns; when all 50 are given out, the one given out longest ago is
  reused (its old printout then no longer writes into Inkside, and the app says so).
- The NeoPen app keeps every stroke with its Ncode page and sends `me.hapke.inkside.action.NEOPEN_INK`
  (no data) when the pen wrote; Inkside then asks its provider (`since`) and puts each stroke on the
  page of the document printed with that pattern, where it was written: into the open document as
  one undo step, else into its saved ink. The points carry how hard the pen was pressed (NeoPen app 0.9),
  and the line gets thicker and thinner by the stylus's rule. The extension's settings (Settings →
  Extensions → NeoPen) have **Thickness** (0.6–6 pt, 2.2 at first) and **Pressure** (0 % = evenly thick);
  both count for what is written from then on (`NeoPenMap.Look`). With the app closed, on its next start. Writing on other
  paper is ignored.
- **Double-tapping** something on a printout with the pen (`NeoPenMagic`) does what the magic button
  does with circled ink: a sum gets its value behind it in the document, and anything an extension's
  `magic` text describes is run ("WW …" adds a wish for the nightly batch). Handwriting and print both
  count. It needs no open window: the nudge starts it, the computer gets a picture of the paper around
  the tap with a ring where it was (`tap: true` in `POST /magic/julia`) and of the whole page (without
  "agent sees pages" only the handwriting around the tap). One buzz = done, two short ones = not; what
  came of it is said in the app when it is next in front; no notifications. The pen's LED lights up blue as
  soon as the tap is noticed; for a yes/no question the Ask extension answers it then shows green (yes, right)
  or blinks red (no, wrong): `verdict` in the action's arguments, from the host (`ask.mjs`), to the NeoPen
  app's `light`. Without network it is tried
  again, by an alarm that wakes the phone, for a day, except actions marked `"now": true`. A double tap is two dots at
  most 2 mm and 0.6 s apart, after a pause of 0.9 s and followed by 0.8 s of quiet (`NeoPenTap`;
  `app/tests/run_neopen_tap_test.sh strokes.jsonl` counts them in real writing); its dots stay off the
  document unless nothing came of it. State: `files/neopen_taps.json`.
- Pattern A(k) is taken to be Ncode page k, its dots starting at the sheet's top left. Tapping the
  circle on a first page once with the pen (before writing) fixes the numbering and any offset for
  good. State per device: `files/neopen.json`.

## For the computer (host)

Nothing to install there. The app tells it what is installed (`POST /extensions/register`;
kept across restarts, with calls still waiting, in `extensions.json` in the host's state
folder), and it passes the agent's calls to the tablet over the events channel and down the
chat stream of the message (`{"type": "extension", …}` lines). A call no device takes within
20 seconds, or does not answer within 45, is queued and sent again whenever a device connects. To try an action by
hand: `POST /extensions/run` with `{"extension": "…", "action": "…", "args": {…}}` (and
`"device": "<its name>"` to say which device);
`GET /extensions` lists what the tablets have registered.
