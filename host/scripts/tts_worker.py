"""Local text-to-speech worker for the bridge (the chat's voice mode).

Kyutai's Pocket TTS (100M parameters, CC-BY-4.0 weights, MIT code): about 4x real time
on the CPU of a base M1, first audio after ~0.1 s, English and German (and fr/es/it/pt/nl)
from the same voices. See host/docs/voice-mode.md for why this model.

stdin: one JSON request per line
  {"id": 7, "text": "...", "lang": "german", "voice": "eve"}   speak (queued, in order)
  {"cancel": 7}                                                 drop it / stop it now
stdout (binary frames, nothing else is written there):
  1 byte kind, 4 bytes id (LE), 4 bytes length (LE), payload
  kind 0 ready (id 0, payload = sample rate as text)
  kind 1 audio: signed 16-bit little-endian mono PCM at that sample rate
  kind 2 done
  kind 3 error (payload = UTF-8 message)

The bridge runs it through uv:
  uv run --python 3.12 --with pocket-tts python scripts/tts_worker.py
"""

import json
import os
import queue
import struct
import sys
import threading

# Frames go to the real stdout; anything a library prints goes to stderr instead.
_out = os.fdopen(os.dup(1), "wb", buffering=0)
os.dup2(2, 1)
sys.stdout = sys.stderr

_out_lock = threading.Lock()


def frame(kind, job_id, payload=b""):
    with _out_lock:
        _out.write(struct.pack("<BII", kind, job_id, len(payload)) + payload)


import numpy as np  # noqa: E402
import torch  # noqa: E402
from pocket_tts import TTSModel  # noqa: E402

torch.set_num_threads(max(1, min(4, (os.cpu_count() or 4) // 2)))

LANGUAGES = {"english", "german", "french", "spanish", "italian", "portuguese", "dutch"}
DEFAULT_VOICE = "eve"

_models = {}
_voices = {}


def model_for(lang):
    if lang not in LANGUAGES:
        lang = "english"
    m = _models.get(lang)
    if m is None:
        m = TTSModel.load_model(language=lang)
        _models[lang] = m
    return m


def voice_for(lang, model, voice):
    key = (lang, voice)
    st = _voices.get(key)
    if st is None:
        st = model.get_state_for_audio_prompt(voice)
        _voices[key] = st
    return st


jobs = queue.Queue()
cancelled = set()
current = {"id": None, "stop": None}
state_lock = threading.Lock()


def run(job):
    jid = int(job["id"])
    lang = job.get("lang") or "english"
    voice = job.get("voice") or DEFAULT_VOICE
    text = str(job.get("text") or "").strip()
    stop = threading.Event()
    with state_lock:
        if jid in cancelled:
            cancelled.discard(jid)
            frame(2, jid)
            return
        current["id"], current["stop"] = jid, stop
    try:
        if text:
            model = model_for(lang)
            try:
                st = voice_for(lang, model, voice)
            except Exception:
                st = voice_for(lang, model, DEFAULT_VOICE)
            for chunk in model.generate_audio_stream(st, text, stop=stop):
                if stop.is_set():
                    break
                pcm = (chunk.clamp(-1, 1).numpy() * 32767).astype(np.int16).tobytes()
                frame(1, jid, pcm)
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
    # Warm the two languages the chat speaks most, so the first reply is not a cold load.
    for lang in ("english", "german"):
        voice_for(lang, model_for(lang), DEFAULT_VOICE)
    sr = str(_models["english"].sample_rate).encode()
    threading.Thread(target=worker, daemon=True).start()
    frame(0, 0, sr)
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
