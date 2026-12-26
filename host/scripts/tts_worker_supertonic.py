"""Second text-to-speech worker for the bridge: Supertone's Supertonic 3 (ONNX, CPU).

Opt-in voices (the "st-…" ids in src/tts.mjs): measured more natural than Pocket TTS
(UTMOS ~4.1-4.25 German, ~4.45 English vs ~4.0 / ~4.4 for Pocket's best voices), but it
does not stream: a sentence is made whole, about 2x real time on the M1, so an answer
starts ~1-2 s later than with Pocket TTS. See host/docs/voice-mode.md.

Same protocol as tts_worker.py (one JSON request per line on stdin, binary frames on
stdout), same output: 24 kHz s16le mono (Supertonic's 44.1 kHz is resampled here), so the
app's player does not care which worker spoke. Each sentence is sent as soon as it is made,
and a cancel takes effect between sentences.

The bridge runs it through uv:
  uv run --python 3.12 --with supertonic --with scipy python scripts/tts_worker_supertonic.py
"""

import json
import os
import queue
import re
import struct
import sys
import threading

_out = os.fdopen(os.dup(1), "wb", buffering=0)
os.dup2(2, 1)
sys.stdout = sys.stderr

_out_lock = threading.Lock()


def frame(kind, job_id, payload=b""):
    with _out_lock:
        _out.write(struct.pack("<BII", kind, job_id, len(payload)) + payload)


import numpy as np  # noqa: E402
from scipy.signal import resample_poly  # noqa: E402
from supertonic import TTS  # noqa: E402

OUT_RATE = 24000
LANGS = {"english": "en", "german": "de", "french": "fr", "spanish": "es", "italian": "it",
         "portuguese": "pt", "dutch": "nl"}
VOICES = {"M1", "M2", "M3", "M4", "M5", "F1", "F2", "F3", "F4", "F5"}
DEFAULT_VOICE = "F1"
# 8 denoising steps: at 5 it is faster but no more natural than Pocket TTS (measured).
STEPS = 8
PAUSE = np.zeros(int(0.22 * OUT_RATE), dtype=np.int16)

tts = TTS(auto_download=True, intra_op_num_threads=max(1, min(4, (os.cpu_count() or 4) // 2)))
_styles = {}


def style(voice):
    v = voice.upper() if voice.upper() in VOICES else DEFAULT_VOICE
    if v not in _styles:
        _styles[v] = tts.get_voice_style(voice_name=v)
    return _styles[v]


def sentences(text):
    """Sentences (lines kept apart too), so the first one plays while the next is made."""
    out = []
    for line in text.split("\n"):
        for s in re.split(r"(?<=[.!?…])\s+(?=[\"'(\[]?[A-ZÄÖÜ0-9])", line.strip()):
            if re.search(r"\w", s):
                out.append(s.strip())
    return out


def pcm(wav, rate):
    a = np.asarray(wav, dtype=np.float32).reshape(-1)
    if rate != OUT_RATE:
        g = np.gcd(int(rate), OUT_RATE)
        a = resample_poly(a, OUT_RATE // g, int(rate) // g)
    return (np.clip(a, -1, 1) * 32767).astype(np.int16)


jobs = queue.Queue()
cancelled = set()
current = {"id": None, "stop": None}
state_lock = threading.Lock()
IN_RATE = int(getattr(tts, "sample_rate", 44100) or 44100)


def run(job):
    jid = int(job["id"])
    lang = LANGS.get(job.get("lang") or "english", "en")
    voice = str(job.get("voice") or DEFAULT_VOICE)
    text = str(job.get("text") or "").strip()
    stop = threading.Event()
    with state_lock:
        if jid in cancelled:
            cancelled.discard(jid)
            frame(2, jid)
            return
        current["id"], current["stop"] = jid, stop
    try:
        st = style(voice)
        first = True
        for s in sentences(text):
            if stop.is_set():
                break
            wav, _ = tts.synthesize(s, voice_style=st, lang=lang, total_steps=STEPS, verbose=False)
            if stop.is_set():
                break
            out = pcm(wav, IN_RATE)
            frame(1, jid, (out if first else np.concatenate([PAUSE, out])).tobytes())
            first = False
        frame(2, jid)
    except Exception as e:  # one bad request must not take the worker down
        frame(3, jid, str(e)[:500].encode("utf-8", "replace"))
    finally:
        with state_lock:
            current["id"], current["stop"] = None, None
            cancelled.discard(jid)


def worker():
    while True:
        job = jobs.get()
        if job is None:
            return
        run(job)


def main():
    style(DEFAULT_VOICE)
    tts.synthesize("Hallo.", voice_style=style(DEFAULT_VOICE), lang="de", total_steps=STEPS)
    threading.Thread(target=worker, daemon=True).start()
    frame(0, 0, str(OUT_RATE).encode())
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except ValueError:
            continue
        if "cancel" in msg:
            cid = int(msg["cancel"])
            with state_lock:
                if current["id"] == cid and current["stop"] is not None:
                    current["stop"].set()
                else:
                    cancelled.add(cid)
            continue
        if "id" in msg:
            jobs.put(msg)
    jobs.put(None)


if __name__ == "__main__":
    main()
