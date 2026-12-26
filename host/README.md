# Inkside host

Runs on your computer so the Inkside tablet app can use an AI agent, run scripts, transcribe
dictation and keep documents in a workspace on the computer. The app works without it;
the host adds those features.

The agent is Claude Code (through the Claude Agent SDK), running as you on this
computer: it uses the login of the `claude` CLI you already have (`claude login` with
your subscription), or an API key. Your credentials never leave this computer and the
app never sees them.

## Run it

Needs Node.js 20+. To have the agent make PDF documents, also `brew install tectonic` (a
self-contained TeX engine; the first document downloads the fonts and packages it uses, later
ones take about a second). Without it everything else works and `create_pdf` says what is missing.

```bash
npm install
npm start
```

On first start the host creates `~/Inkside` (the workspace), gives itself an id and a name
(the computer's name) and an access token, and prints the token to enter in the app.

## Connect a tablet

In the app: **⋮ → Connect a computer**, and paste the access token the host prints when it
starts (`npm run token` prints it again). That is all a device needs: the token carries where
to reach the host — `INKSIDE_PUBLIC_URL` if you set one (a TLS proxy, see below), else this
computer's addresses on its networks.

Every request needs an access token. Nothing else lets a device in — not being on the same
network, not even being this computer. Without a token a request gets `401`.

## Settings

All optional — in the environment or in `host/.env` (see `.env.example`).

| Variable | Default | |
|---|---|---|
| `WORKSPACE_ROOT` | `~/Inkside` | Where documents and projects live; the agent works in here. |
| `PORT` / `HOST` | `8787` / `0.0.0.0` | Where the host listens. |
| `INKSIDE_HOST_NAME` | the computer's name | Name shown in the app. |
| `INKSIDE_STATE_DIR` | `~/.config/inkside-host` | The host's id and name. |
| `BRIDGE_TOKEN` | made on first start | The owner's access token. Unset, the host makes one and keeps it in `<state dir>/owner-token`. Setting it also makes the host **shared** (see [Sharing a computer](#sharing-a-computer)). Put TLS in front of a host on the internet: the token travels in a header. |
| `INKSIDE_PUBLIC_URL` | — | Where devices reach the host (comma-separated, e.g. `https://inkside.example.com`). The access token carries it, so a device needs nothing else. Unset: this computer's addresses on its networks. |
| `INKSIDE_SHARED` | on with a token | `0`: a token, but not shared (the token holder gets everything your user account has; only if the token is yours alone). `1`: shared without a token. |
| `INKSIDE_FIXED_MODEL` | on when shared | `1`: the model and provider are yours to set; devices cannot change them (the app hides those settings). `0` lets devices pick on a shared host. |
| `INKSIDE_SANDBOX_DOMAINS` | `pypi.org,files.pythonhosted.org` | Shared host: the only hosts the agent's commands and scripts may reach. Empty: none. |
| `INKSIDE_INTERNET` | off | Shared host: `1` lets the agent reach the whole public internet — its commands may connect to any public host, and it gets `WebFetch`. Addresses of this computer, your LAN and tailnet stay refused (checked after DNS). Names this computer blocks (e.g. in `/etc/hosts`, resolving to `0.0.0.0`) stay unreachable too; the agent is told so instead of blaming the sandbox. |
| `INKSIDE_DICTATION` | off when shared | Shared host: `1` turns dictation on. Audio is decoded by ffmpeg outside the sandbox, so it is off unless you choose it. |
| `TRANSCRIBE_TERM_BOOST` | `4` | How strongly dictation favours the **dictation words** (Settings → AI → Dictation words; kept in `<workspace>/.canvas/dictation-terms.json`). The model decodes with a beam search that boosts them, then what it is known to mishear (`Quick Sort = quick sword`) is replaced and every word gets its own spelling. Raise it if names still come out wrong, lower it if ordinary words turn into them. |
| `INKSIDE_LENT_MIC` | off when shared | Shared host: `1` lets your devices dictate with each other's microphone (a phone lends its microphone to the tablet). Only for a host whose token only you hold; needs dictation on. Testers' tokens never get it. |
| `INKSIDE_WEB_SEARCH` | on | `0` takes web search away from the agent. It runs on Anthropic's side, never from this computer; `WebFetch` is only offered with `INKSIDE_INTERNET=1`, because it fetches from here. |
| `TECTONIC_BIN` | `tectonic` | Where the PDF engine is, if it is not on the path. |
| `INKSIDE_MAX_RUNS` | `3` | Shared host: agent replies running at once; more get `429`. |
| `INKSIDE_AUTO_UPDATE` | on | Keeps the agent's Claude Code current: every 6 hours the host looks for a newer `@anthropic-ai/claude-agent-sdk` in the range `package.json` allows (same minor), installs it, checks that it starts (else puts the old one back) and restarts itself once no reply, script or request is running. `0` turns it off. Run from a terminal, it only says that a restart would pick it up. |
| `BRIDGE_USE_API_KEY` + `ANTHROPIC_API_KEY` | — | Use an API key instead of the `claude` login. |
| `INKSIDE_IMPROVE` | off | Developer setup: `1` enables the `/improve` endpoints (an agent that edits this repository). Never on a shared host. |
| `ADB_SERIAL` | — | Developer setup: where the Improve chat installs rebuilt APKs. |

## Run it in the background (macOS)

A LaunchAgent can keep it running: `scripts/ensure_bridge.sh` checks `/health` and
starts the host when it is down. Point a LaunchAgent at it with `StartInterval` 120,
`RunAtLoad` and `AbandonProcessGroup`. Logs go to `host/logs/bridge.log`.

## Sharing a computer

With `BRIDGE_TOKEN` set the host is **shared**: the people you give the token are guests,
who get the workspace and nothing else on the computer.

- **The agent runs in the OS sandbox** (Seatbelt on macOS, bubblewrap on Linux, through
  the Claude Agent SDK). Its commands can write only in the workspace, cannot read home
  directories, this repository, the host's state or Claude's config, reach only
  `INKSIDE_SANDBOX_DOMAINS` over the network (any public host with `INKSIDE_INTERNET=1`; never
  this host or your LAN), and see no
  secrets in their environment (`*KEY*`, `*TOKEN*`, `*SECRET*`, … are removed). There is no
  way to run a command outside the sandbox, and if the sandbox cannot start the reply fails
  instead of running unsandboxed.
- **Only plain tools**: Bash, Read, Write, Edit, Glob, Grep, NotebookEdit, TodoWrite and
  the host's own canvas and learning tools. No web tools (they would run outside the
  sandbox), no subagents. A hook holds the file tools to the workspace, symlinks resolved.
- **None of your Claude Code setup is loaded**: no settings, hooks, MCP servers, plugins
  or `CLAUDE.md`, neither yours nor any a guest writes into the workspace. Credentials
  must come from `claude login` or `host/.env`, not from `~/.claude/settings.json`.
- **Scripts** (`/run`) run in the same sandbox, through `@anthropic-ai/sandbox-runtime`,
  with a clean environment.
- **The file routes** refuse anything outside the workspace, including through a symlink,
  and the host's own folders (`.canvas`, `.trash`, `.learning`, …); the host never writes
  through a symlink planted in its folders.
- **Off for guests**: the `/improve` endpoints, switching model or provider, stopping or
  resetting every chat at once, anything about where the host keeps its files, and
  dictation unless `INKSIDE_DICTATION=1` (its audio decoding runs outside the sandbox).

**Over the internet**, put the host behind a TLS reverse proxy on a domain name and let it
listen only locally (`HOST=127.0.0.1`). Devices then enter the bare name (`inkside.example.com`)
and the token; the app uses HTTPS for names like that, no tailnet needed. A path works too
(`example.com/inkside`): pass it in `X-Forwarded-Prefix` so the login cookie stays on that path.
Let replies stream. With nginx:

```nginx
location / {                        # or: location ^~ /inkside/ {
    proxy_pass http://127.0.0.1:8787;   #     proxy_pass http://127.0.0.1:8787/;
                                        #     proxy_set_header X-Forwarded-Prefix /inkside;
    proxy_http_version 1.1;
    proxy_set_header Connection "";
    proxy_set_header Host $host;
    proxy_buffering off;            # agent replies and /events stream
    proxy_request_buffering off;
    proxy_read_timeout 3h;
    proxy_send_timeout 3h;
    client_max_body_size 200m;      # uploads, PDF export
}
```

The host may also run on another computer than the proxy, for example one reached through an
SSH reverse tunnel (`ssh -N -R 127.0.0.1:3460:127.0.0.1:8787 proxy-host`, then `proxy_pass` to
port 3460). Set `INKSIDE_PUBLIC_URL` to the proxy's address so the access token carries it.

On Linux, install `bubblewrap` and `socat` first (`apt install bubblewrap socat`); the host
warns at startup if they are missing.

**What sharing does not separate:** guests share one workspace. Everyone with the token
sees everyone's documents and chats, and their agents can change each other's files. For
separate people, run one host per person (a container or OS user each, each with its own
token and workspace). For the strongest boundary, run a shared host as its own OS user
or in a VM or container, so even a flaw in the sandbox reaches nothing of yours.

### Testers and their usage

Give each tester a token of their own, so you can see who used how much:

```
npm run testers -- add anna        # prints Anna's token
npm run testers -- list
npm run testers -- remove anna
npm run usage                      # runs, tokens and cost per tester
```

Tokens live in `<state dir>/tokens.json` (`INKSIDE_STATE_DIR`, `--state DIR`); the host
re-reads it when it changes, so no restart is needed. Your own `BRIDGE_TOKEN` shows up as
`owner`. Every agent run is appended to `<log dir>/usage.jsonl` (`BRIDGE_LOG_DIR`) on this
computer only: nothing serves it over HTTP. On a shared host the model is the one it was
started with (`CLAUDE_MODEL`), whatever was saved before.

In the app a tester only enters the token: with no address it connects to the Inkside
test computer (`https://inkside.hapke.me`), over the internet.

## Security and operations

- Only devices on this computer's network may connect (see above), or, with a token,
  devices that carry it. Unauthenticated `/health` says only that the device is not
  allowed and why.
- Web pages cannot use the host: it sends no CORS headers, refuses requests from other
  origins, and refuses requests let in without a token that name it by an unknown host
  name (DNS rebinding).
- Without a token the agent runs as you, with your permissions, and so do scripts: anyone
  who can reach the host can do what you can. Don't run it on public or shared networks;
  set a token (which makes it shared and sandboxed) if you must.
- **Crash reports** from the app are uploaded to `host/logs/crashes/` (newest 50 kept;
  `BRIDGE_LOG_DIR` moves it). Nothing is sent anywhere else.
- **Deleted files** go to `<workspace>/.trash/`; the app's *Recently deleted…* restores them.
- Errors come back as JSON with a `requestId` that matches the log; the host shuts down
  cleanly on SIGTERM/Ctrl-C.

## Learning Mode

Settings → AI → **Learning Mode** (lightning icon) turns every chat into an
adaptive tutor. The switch travels with each message (`learningMode` in
`/chat/stream`) and is also stored on the host (`POST /learning/mode`).

- **A learner model per project, per-chat conversations.** What the student
  knows lives in `workspace/.learning/state.json`, one model per project
  (documents outside any project share one), shared by that project's chats;
  each chat keeps its own session. The agent only sees the model of the project
  its chat runs in, in the prompt and through the tools. Concepts sit on a ladder: not_encountered → explained → recalled
  → applied → transferred → mastered. Only the student's own responses move a
  concept past "explained", and "mastered" needs "transferred" first — the
  store enforces both.
- **Learning goals vs tutor policy.** Documents get goals (what the student
  should be able to do) with a policy each: `self-solve`, `guided` or
  `reference`. A worksheet's exercises ("Aufgabe 3", "Exercise 2.1") are cut
  out of its text by `src/exercises.mjs` when it is uploaded or attached as a
  learning goal, and become one goal each right away. When the student names
  an exercise, its text goes into the prompt; any other is one
  `mcp__docs__exercise` call away, so the agent never parses the PDF for a task.
  PDFs without exercise headings are queued for the agent to set goals.
- **Hint ladder.** Self-solve tasks go 1 nudge → 2 conceptual hint
  → 3 strategy → 4 partial → 5 full solution, one rung per turn, with the
  student coming back between rungs (skipping needs a reason).
- **No questions.** The tutor does not ask check, transfer or clarifying
  questions unless the student asks to be quizzed.
- **Weekly goal and study plan.** A project can have a weekly study-time goal.
  `src/planner.mjs` decides what to study next: topics come back for review
  after an interval that grows with their level and with each repeated showing
  (a slip resets it), and never before they are due; a review asks for the next
  rung. Open goals start only once their topics have been met — missing ones
  are learned first (at most two new topics a session). The session is sized to
  what the weekly goal still needs per remaining day; the tablet reports this
  week's study time (`studyWeek` in `/chat/stream`, or the plan request).

- **Adaptive practice** (`src/practice.mjs`), after Chung, Zhang, Kung,
  H. Bastani and O. Bastani, *Effective Personalized AI Tutors via LLM-Guided
  Reinforcement Learning* (SSRN 6423358). When the student asks to practise a
  topic, the tutor poses one problem at a time at the difficulty (easy, medium,
  hard, very hard) a learner model picks for this student. A practice *module*
  (a chapter-sized topic) is a POMDP over initial performance c1, mastery
  ceiling c2 and learning speed τ; the observation is the number of
  **meaningful attempts** a problem took — the tutor logs each hand-in and
  whether it changed the approach, method, logic or result (a fixed slip,
  notation or a neater rewrite does not count). A particle filter keeps the
  belief, model predictive control (50 rollouts × 10 steps) picks the
  difficulty whose shaped reward (1 on the desired level from normalised skill
  vs 0.2/0.4/0.6, minus 0.25 per level off) is best, kept within one level of
  the desired difficulty. A shown solution is a censored observation; a
  problem left without work is ignored. A new module's prior comes from the
  student's earlier modules (difficulty, time, meaningful attempts and their
  trend, and two LLM-judged signals: **chat quality** 0–10 per problem,
  answer-seeking vs explanation-seeking, and **reflective engagement** 0/1 per
  student message): a small gradient-boosted model once there are enough
  earlier modules, a gentle hand-set prior before that. The judges run on a
  small model in the background (`INKSIDE_JUDGE_MODEL`, default `haiku`).
  **Guardrail:** no partial or full solution on a practice problem before the
  student has made a meaningful attempt (the store refuses). The app's
  Learning view shows each module with its skill, next difficulty and a
  Practise button. Since there is no pilot data, θ is a grid scaled to
  handwritten work (c1 ∈ [0.4, 2.6], c2 ∈ [0.3, 1.6], τ ∈ [0.1, 0.5]) plus the
  student's own earlier fits. Tests: `npm run test:practice`.

The agent works through the `learning` MCP tools (`learner_state`,
`record_evidence`, `set_goals`, `hint_step`, `complete_goal`, `study_plan`,
`practice_plan`, `practice_start`, `practice_attempt`, `practice_end`);
the policy, a compact learner summary and the top of the study plan go into
each turn's prompt while the mode is on.
`GET /learning/state?project=` (counts), `GET /learning/model` (everything,
or one project with `?project=`), `POST /learning/reset` (`{project}`, one
project only), `GET /learning/plan?project=&studiedMin=&daysLeft=` and
`POST /learning/weekly-goal` (`{project, minutes}`, 0 clears it) are for the
app.

## Page viewing

Settings → AI → **Agent can see my pages** decides whether the agent may take
screenshots of the user's pages (`mcp__canvas__view_pages`). The switch travels
with each message (`allowPageView` in `/chat/stream`); when it is off the host
leaves the tool out and tells the agent so, and the app refuses page captures.

## Documents

The agent gets four document tools (`src/docTools.mjs`, served as the `docs` MCP server):

- `read_pdf` reads a workspace PDF by page range from the host's text cache
  (`.canvas/pdf-text`, filled when a PDF arrives and refreshed every two minutes), so a PDF
  named in chat is read in milliseconds instead of being converted afresh. `search_pdf` and
  `list_pdfs` find the right file and pages.
- `create_pdf` makes a typeset PDF from markdown with LaTeX maths (`src/pdfDoc.mjs`). The agent
  writes only content; the template sets fonts, spacing, title block, tables and code. Text is
  escaped, maths is filtered for commands that could read files, and tectonic runs with
  `--untrusted`. The system prompt tells the agent to make a PDF for any document unless the user
  names another format.

A message's `documents` entries are `{ name, data }` uploads or `{ name, workspacePath, role }`
files already in the workspace (nothing is uploaded or copied). `role: "reference"` documents
are remembered for the rest of the chat (`.canvas/agent-refs.json`): each later turn lists them
and the agent is told to consult them and cite pages.

## Visualizations

Artifact pages (`/artifacts/*.html`) get the kit in `assets/artifact.js` (`Ink.plot`,
`Ink.sliders`, `Ink.colors`) and the house stylesheet, so the agent supplies only data and
structure. `?theme=` (base64url JSON of colours, sent by the app) sets the palette to the app's
current theme; only validated `#rrggbb` values are used.

## Tests

```bash
npm test                                 # offline checks (own port, scratch workspace)
npm run test:docs                        # markdown → PDF, maths filtering, page specs
node scripts/test_bridge.mjs --agent     # also drives the real agent (uses your quota)
```

## Improve (developer setup)

The app has no Improve chat any more. With `INKSIDE_IMPROVE=1` (never on a shared host) the
host keeps its `/improve` endpoints, which let an agent change this repository (`APP_ROOT`)
and, when `ADB_SERIAL` is set, rebuild the APK (`app/build.sh`) and install it. Off, they
answer `404` (except `/improve/provider`, which the app's settings use).

## Agent → canvas

Agents **cannot** place notes, images or other annotations on the canvas; ink, images
and notes are the user's. They may open the editor or a PDF by writing JSON into
`<workspace>/.canvas/pending/` (or `POST /canvas/command`):

```json
{"op":"file.open","path":"rel/path.py"}
{"op":"pdf.open","path":"notes.pdf"}
```

Ops: `file.open` (`script.add` legacy alias), `pdf.open`, `pdf.create` (`pdf.add` legacy
alias). Unknown ops or fields are rejected.

| Route | Purpose |
|---|---|
| `GET /events` | SSE push channel (canvas commands, rejections) |
| `POST /canvas/command` | Enqueue directly — the test seam for the file mechanism |
| `POST /canvas/ack` | Tablet confirms a batch was applied |
| `POST/GET /canvas/state` | Tablet reports what is on the canvas; the agent reads it |
| `GET /canvas/prompt` | Preview the canvas context injected into the prompt |
| `POST/GET /study/decks` | Card mirror from the tablet |
| `POST /study/reviews` | Append review results (SM-2 grade; `<3` counts as a lapse) |
| `GET /study/stats` | Weak-spot rollup, worst topic first |

Agent runs are tracked **per chat**, so a second conversation does not cancel the first.
