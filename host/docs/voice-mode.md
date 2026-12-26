# Voice mode: which text-to-speech model, and why

Voice mode reads every chat reply aloud: the bridge turns the reply into speech with a local
model and streams the audio to the tablet (`POST /tts`, see `src/tts.mjs` and
`scripts/tts_worker.py`; the app side is `VoiceMode.java`).

Requirements: lightweight enough to run next to everything else on a **base M1 MacBook Air
(16 GB)**, a realistic voice, **German and English**, streaming (the first words should play
within a second), a license that fits an Apache-2.0 app, and several voices to pick from.

## Research (November 2026)

Measured on this Mac (M1, 16 GB) where it says "measured"; other figures are from the projects' own pages
(Phonon's numbers are the vendor's own).
"RTF×" = seconds of audio per second of compute (higher is faster).

| Model | Size | License (weights) | German | Streaming | Speed on this M1 | Notes |
|---|---|---|---|---|---|---|
| **Kyutai Pocket TTS** (Jan 2026; languages Apr 2026) | 100M | CC-BY-4.0 (code MIT), ungated without cloning | yes (de, en, fr, es, it, pt, nl) | yes, ~0.1 s to first audio | **measured 4.3× real time on the CPU** (2 threads), 110 ms first chunk, ~0.5 GB RAM per language | 27 built-in voices, every voice speaks every language. Blind English Elo 2056, close to Kokoro (2043) ([Gradium](https://gradium.ai/blog/release-phonon-open-weight)); German WER 1.9 % |
| Gradium Phonon 40m (open weights Oct 2026) | 40–50M | **CC-BY-NC-4.0**, gated | yes (de model or multilingual) | yes, ~17 ms | vendor: 11× real time on one M5 core | Best scores of the small ones (en Elo 2117, de WER 0.5 %), but non-commercial and gated: ruled out for an Apache-2.0 app |
| Qwen3-TTS 0.6B CustomVoice (Jan 2026) | 0.6B | Apache-2.0 | yes (10 languages) | yes | **measured 1.0–1.3× real time (MLX 8-bit), 5.6 GB peak memory** | Expressive, instructable; too heavy for a base M1 next to the chat's own models; barely real time |
| Qwen3-TTS 1.7B | 1.7B | Apache-2.0 | yes | yes | slower than the 0.6B | Not lightweight |
| Kokoro-82M | 82M | Apache-2.0 | **no** (en, ja, zh, fr, es, it, pt, hi) | no (whole sentences) | fast | No German: ruled out |
| Chatterbox Multilingual | ~0.5B | MIT | yes (23 languages) | partly | not measured; 5× the size of Pocket TTS | Good quality and cloning, too heavy for this Mac |
| Kyutai TTS 1.6B (Unmute) | 1.6B | — | no (en, fr) | yes | needs a GPU for real time | No German |
| Voxtral 4B TTS | 4B | — | yes | yes | ~8 GB bf16 | Not lightweight |
| Piper | 20–60M | MIT / per voice | yes | yes | very fast | Robotic next to the above |
| XTTS-v2, F5-TTS, Fish/OpenAudio | 0.3–0.5B+ | non-commercial | yes | partly | slow on M1 | License |

Intelligibility check (this Mac): Pocket TTS output transcribed with Parakeet-TDT-0.6B-v3 came
back word for word in both languages, e.g. German (voices juergen, eve, alba): *"Klar, das
schaue ich mir an. Die Datei wird beim Speichern nicht neu geladen, deshalb siehst du die alte
Version. Ich habe das jetzt behoben, probier es bitte noch einmal."*

## Choice: Kyutai Pocket TTS

The only candidate that meets every requirement at once: small (100M, runs on the CPU, so the
GPU stays free for the chat's local models and dictation), clearly faster than real time on a
base M1, German and English from the same voices, streaming with ~0.1 s to the first audio, and
a permissive license without gating. Phonon scores higher but is non-commercial; Qwen3-TTS is
more expressive but ~4× slower here and needs 5+ GB.

## How it is wired

- `scripts/tts_worker.py` — one long-lived worker (`uv run --python 3.12 --with pocket-tts`),
  the English and German models loaded once (~30 s cold start, the first time also downloads
  ~0.5 GB). Binary framed PCM on stdout, cancellable.
- `src/tts.mjs` — Markdown → speakable text (no code blocks, URLs, LaTeX, emphasis marks;
  list items and headings end a sentence), English/German picked **per paragraph** (a mixed
  reply switches model where its language switches), long replies cut at ~6000 characters.
  `POST /tts {text, voice, lang?}` streams `audio/pcm` (s16le mono, `X-Sample-Rate: 24000`,
  `X-Speech-Lang`: the language it ends in); the tablet hanging up stops the generation.
  `lang` is the language of the piece read before, used when a piece gives no clue itself.
- Read while it is written: the app does not wait for the whole reply. `SpeechChunker.java`
  cuts the streaming reply into finished pieces (the first sentence as soon as it is written,
  then whole lines; never inside code, formulas, emphasis or links), and `VoiceMode` asks
  for one piece after the other, fetching the next while the one before plays, all into one
  `AudioTrack`, so the pieces follow without a gap. Each piece passes the `X-Speech-Lang`
  of the one before as its `lang`.
- Tap a message in the chat (a reply, or one of yours) → its menu → **Read aloud**, whether
  voice mode is on or not; **Stop reading** while something is read. `GET /tts/voices[?warm=1]` lists the voices and,
  with `warm=1` (sent when voice mode is switched on), loads the model ahead of the first reply.
- Shared hosts: like dictation, opt-in (`INKSIDE_VOICE_MODE=1`, else `INKSIDE_DICTATION`).
- Voices offered (Settings → AI → Voice, and Professor mode's own voice): Eve (default), Alba,
  Jane, Anna, Marius, Jean, Michael, Jürgen, Vera, George, Mary; audiobook narrators Caro,
  Peter, Bill (Pocket TTS); Lena, Sophie, Clara, Felix, Jonas, Max (Supertonic 3, below). Any of
  the 27 Pocket TTS voices can be added to `TTS_VOICES` in `src/tts.mjs` and
  `VoiceMode.VOICES` in the app.
- Professor mode speaks with a voice of its own when one is picked (Settings → AI assistant →
  Professor's voice, or hold the professor → Voice); else with the chat's.

## Letters and maths (December 2026)

Professor mode says formulas in words ("f von x"). Pocket TTS's German model cannot say a bare
letter: "f von x ist stetig" came back from speech recognition as "Fans ist stetig", "Von Gex
ist stetig", "Von Exis stetig" (the user heard "fef von x"). Every single letter left in German
speech is therefore spelled with its German name (`src/speechLetters.mjs`), as are `f(x)`,
`f'`, `x²`, `aRb`, Greek letters and maths signs in plain text. Spellings measured with
`scripts/tts_letters_bench.py` (6 maths sentences × 4 voices × 2 runs, Parakeet word error
rate against the letters meant):

| Spelling | WER | Sentences exactly right |
|---|---|---|
| bare letters ("f von x") | 0.33 | 3/48 |
| old names ("Ef von Ix", "Ge Strich") | 0.13 | 26/48 |
| current ("Eff von Ix", "Geh Strich") | ≤ 0.13 | (most misses are the scorer: "G'" for "Geh Strich", "1" for "eins") |

"Ge Strich" was heard as "gestrich", "Geh Strich" as "G'". Letter by letter, "Jot" fails
(heard "Jod"), "Be"/"Ge" miss 2 of 8, "Beh"/"Geh" none. English says letters right except
"a" (the article): a capital "A" is said as the letter (8/8; "ay" came back as "i" 6 of 8).
Also fixed: single letters and "in"/"an" no longer count as English words, so "a R b und a
gleich b" stays German; English "by", "my", "why" are no longer spelled out ("B Y").
Checked on 311 real Professor answers and 640 chat replies from the sessions.

## More natural voices (December 2026)

Measured on this M1 (a VM was using one core at the time). Naturalness = UTMOS (automatic MOS
predictor, 1-5, `utmos22_strong`), 3 professor sentences per voice; intelligibility = Parakeet
WER (0 for every voice below).

| Model / voice | UTMOS German | UTMOS English | First audio | Speed | RAM |
|---|---|---|---|---|---|
| Pocket TTS (6 layers), Anna / Vera | 4.01 | 4.35-4.37 | 0.08 s | 3.7× real time | 1.1 GB |
| Pocket TTS, George / Caro (narrator) | 3.99 | 4.37 | | | |
| Pocket TTS, Peter (narrator) | 3.91 | 4.15 | | | |
| Pocket TTS, Eve (default) / Jürgen / Marius | 3.73 / 3.44 / 2.47 | 4.30 / 3.85 / 3.06 | | | |
| Pocket TTS German 24 layers (`german_24l`) | 3.7-4.1 (no better) | | 0.2 s | 1.4× | 3 GB, 40 s load |
| **Supertonic 3** (Supertone, 99M, ONNX), 8 steps | **4.06-4.25** | **4.34-4.49** | 1.3-3.9 s (whole sentence) | 1.9-2.3× | 0.7 GB |
| Supertonic 3, 5 steps | 3.73-4.09 (no better than Pocket) | | 0.9-2.6 s | 2.6-2.9× | |

Not taken: Pocket's 24-layer German model (not more natural, 2.7× slower); NVIDIA Magpie TTS
Multilingual 357M (GPU figures only, MLX/Core ML ports unmeasured); Voxtral TTS 4B
(CC-BY-NC, 8 GB); Qwen3-TTS (1× real time, 5.6 GB, see above).

Supertonic 3 is offered as opt-in voices (`st-…`): `scripts/tts_worker_supertonic.py`, a
second worker (same frame protocol, resampled to 24 kHz), started on first use and quit after
10 minutes without a request. It does not stream, so each sentence is made whole and sent
on its own; an answer starts ~1-2 s later than with Pocket TTS, after which it keeps ahead (the
app fetches the next piece while one plays). License: code MIT, weights BigScience OpenRAIL-M
(use restrictions, e.g. no impersonation; fine for reading the user's own replies). The
weights (~400 MB) download into `~/.cache/supertonic3/` the first time.
