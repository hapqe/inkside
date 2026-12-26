"""How well Pocket TTS's German model says letters (Professor mode's "f von x"): each spelling
scheme in whole sentences, several voices and runs, transcribed by Parakeet; word error rate
against the letters meant (lower is better). Numbers of Dec 2026: host/docs/voice-mode.md.

  uv run --python 3.12 --with pocket-tts --with parakeet-mlx --with soundfile \
      python scripts/tts_letters_bench.py [config.json]

Without a config it runs the built-in one (bare letters, the old names, the current ones).
"""
import sys, json, os, re, tempfile, numpy as np, soundfile as sf
from pocket_tts import TTSModel
from parakeet_mlx import from_pretrained
CONFIG = {'lang': 'german', 'voices': ['eve', 'juergen', 'marius', 'alba'], 'runs': 2, 'schemes': {'bare': {}, 'old': {'a': 'A', 'b': 'Be', 'f': 'Ef', 'g': 'Ge', 'i': 'I', 'k': 'Ka', 'n': 'En', 'p': 'Pe', 'q': 'Ku', 'r': 'Er', 't': 'Te', 'u': 'U', 'v': 'Fau', 'x': 'Ix', 'K': 'Ka', 'R': 'Er'}, 'new': {'a': 'A', 'b': 'Beh', 'f': 'Eff', 'g': 'Geh', 'i': 'I', 'k': 'Kah', 'n': 'Enn', 'p': 'Peh', 'q': 'Kuh', 'r': 'Err', 't': 'Teh', 'u': 'U', 'v': 'Fau', 'x': 'Ix', 'K': 'Kah', 'R': 'Err'}}, 'phrases': ['{f} von {x} ist stetig.', 'Also gilt {a} {R} {b} und {b} {R} {a}.', 'Leite {f} nach {t} ab, dann bleibt {g} Strich von {t}.', 'Wir setzen {u} plus {v} in {K} ein.', 'Die Summe von {i} gleich eins bis {n}.', 'Sei {p} eine Primzahl und {q} größer als {p}.'], 'alias': {'a': 'a', 'be': 'b', 'ef': 'f', 'ge': 'g', 'i': 'i', 'ka': 'k', 'en': 'n', 'pe': 'p', 'ku': 'q', 'er': 'r', 'te': 't', 'u': 'u', 'fau': 'v', 'ix': 'x', 'beh': 'b', 'eff': 'f', 'geh': 'g', 'kah': 'k', 'enn': 'n', 'peh': 'p', 'kuh': 'q', 'err': 'r', 'teh': 't', 'iks': 'x', 'vau': 'v', 'es': 's'}}
cfg = json.load(open(sys.argv[1])) if len(sys.argv) > 1 else CONFIG
m = TTSModel.load_model(language=cfg["lang"])
asr = from_pretrained("mlx-community/parakeet-tdt-0.6b-v3")
alias = cfg["alias"]
def norm(s): return [alias.get(w, w) for w in re.sub(r"[^\w\s]", " ", s.lower()).split()]
def wer(r, h):
    d = list(range(len(h) + 1))
    for i in range(1, len(r) + 1):
        prev, d[0] = d[0], i
        for j in range(1, len(h) + 1):
            cur = min(d[j] + 1, d[j-1] + 1, prev + (r[i-1] != h[j-1])); prev, d[j] = d[j], cur
    return d[len(h)] / max(1, len(r))
WAV = os.path.join(tempfile.mkdtemp(), "p.wav")
states = {v: m.get_state_for_audio_prompt(v) for v in cfg["voices"]}
for scheme, names in cfg["schemes"].items():
    tot = 0; n = 0; exact = 0
    for ph in cfg["phrases"]:
        text = re.sub(r"\{(\w)\}", lambda mm: names.get(mm.group(1), mm.group(1)), ph)
        ref = norm(re.sub(r"\{(\w)\}", lambda mm: mm.group(1), ph))
        for v in cfg["voices"]:
            for r in range(cfg["runs"]):
                a = np.concatenate([c.numpy() for c in m.generate_audio_stream(states[v], text)])
                sf.write(WAV, a, m.sample_rate)
                hyp = asr.transcribe(WAV).text
                e = wer(ref, norm(hyp)); tot += e; n += 1; exact += e == 0
                print(json.dumps({"scheme": scheme, "voice": v, "text": text, "hyp": hyp.strip(), "wer": round(e, 3)}, ensure_ascii=False), flush=True)
    print(json.dumps({"SUMMARY": scheme, "wer": round(tot / n, 3), "exact": f"{exact}/{n}"}), flush=True)
