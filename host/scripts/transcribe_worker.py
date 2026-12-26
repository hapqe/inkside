"""Local speech-to-text worker for the bridge.

Loads one model up front (on the Mac's GPU via MLX) and answers one JSON request
per stdin line: {"id": ..., "path": "/abs/audio", "terms": ["Inkside", ...]} →
{"id": ..., "text": "..."} or {"id": ..., "error": "..."}. `terms` (optional) are the
user's dictation words: Parakeet then decodes with a beam search that boosts them,
Whisper gets them as its initial prompt. Audio is decoded with ffmpeg, so any format the
tablet records works; language is auto-detected per clip.

TRANSCRIBE_ENGINE picks the library ("whisper" → mlx-whisper, "parakeet" →
parakeet-mlx) and TRANSCRIBE_MODEL the Hugging Face repo. The bridge sets both
and runs this through uv with the matching package:
  uv run --python 3.12 --with mlx-whisper python scripts/transcribe_worker.py
"""

import json
import os
import sys

# Exit code that tells the bridge to start a fresh worker and retry the clip.
EXIT_RESTART = 3

ENGINE = os.environ.get("TRANSCRIBE_ENGINE", "whisper")
MODEL_ID = os.environ.get("TRANSCRIBE_MODEL", "mlx-community/whisper-large-v3-mlx")


def reply(obj):
    sys.stdout.write(json.dumps(obj) + "\n")
    sys.stdout.flush()


def is_gpu_oom(e):
    s = str(e)
    return "Insufficient Memory" in s or "OutOfMemory" in s


def free_gpu_cache():
    """Hand MLX's buffer cache back to the system (the weights stay loaded)."""
    try:
        import mlx.core as mx

        mx.clear_cache()
    except Exception:
        pass


def load_whisper():
    import mlx.core as mx
    from mlx_whisper.transcribe import ModelHolder, transcribe

    # Don't hoard freed GPU buffers between clips: on a busy Mac that memory is
    # what the next clip's command buffer runs out of.
    mx.set_cache_limit(256 * 1024 * 1024)

    # Warm the same cache transcribe() reads, so the first clip is not a cold load.
    ModelHolder.get_model(MODEL_ID, mx.float16)

    def run(path, terms):
        result = transcribe(
            path,
            path_or_hf_repo=MODEL_ID,
            # Each clip stands alone; carrying text over only invites repeats.
            condition_on_previous_text=False,
            # Spelled out once, the names are what Whisper expects to hear.
            initial_prompt=("Glossary: " + ", ".join(terms) + ".") if terms else None,
        )
        return str(result.get("text", ""))

    return run


# Log-probability added when the beam completes a dictation word. 4 lets "Quick Sort"
# beat "quick sword" without dragging common words towards the list.
TERM_BOOST = float(os.environ.get("TRANSCRIBE_TERM_BOOST", "4"))
# Beam search drops the last word of a clip unless some silence follows it.
TAIL_PAD_S = 1.0


def load_parakeet():
    import mlx.core as mx
    from parakeet_mlx import Beam, DecodingConfig, boost, from_pretrained
    from parakeet_mlx.audio import get_logmel, load_audio

    model = from_pretrained(MODEL_ID)
    pre = model.preprocessor_config
    configs = {}

    def config_for(terms):
        key = tuple(sorted({t.lower() for t in terms}))
        if key not in configs:
            configs.clear()  # one list is in use at a time; don't keep old boosters around
            booster = boost.lift(
                # Case-insensitive: the vocabulary has "quick" and "Quick" alike.
                boost.prebind(str.lower, boost.words({t: TERM_BOOST for t in key})),
                model.vocabulary,
            )
            configs[key] = DecodingConfig(decoding=Beam(beam_size=5, booster=booster))
        return configs[key]

    def run(path, terms):
        if not terms:
            return model.transcribe(path).text  # greedy: the old, fastest path
        audio = load_audio(path, pre.sample_rate, mx.bfloat16)
        if len(audio) < pre.hop_length:
            raise ValueError("audio too short")
        audio = mx.concatenate([audio, mx.zeros((int(TAIL_PAD_S * pre.sample_rate),), dtype=audio.dtype)])
        result = model.generate(get_logmel(audio, pre), decoding_config=config_for(terms))[0]
        return result.text

    return run


def main():
    run = load_parakeet() if ENGINE == "parakeet" else load_whisper()
    reply({"ready": True, "engine": ENGINE, "model": MODEL_ID})
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        req_id = None
        try:
            req = json.loads(line)
            req_id = req.get("id")
            terms = [str(t) for t in (req.get("terms") or []) if str(t).strip()]
            try:
                text = run(req["path"], terms)
            except Exception as e:
                if not is_gpu_oom(e):
                    raise
                # The GPU ran short (other apps, a long clip): free what we can, try once more.
                free_gpu_cache()
                text = run(req["path"], terms)
            reply({"id": req_id, "text": text.strip()})
        except Exception as e:  # one bad clip must not take the worker down
            if is_gpu_oom(e):
                # Metal can stay wedged after an out-of-memory; a fresh process starts clean.
                reply({"id": req_id, "error": str(e), "restart": True})
                sys.exit(EXIT_RESTART)
            reply({"id": req_id, "error": str(e)})
        finally:
            free_gpu_cache()


if __name__ == "__main__":
    main()
