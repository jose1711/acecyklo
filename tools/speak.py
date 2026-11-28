#!/usr/bin/env python3
"""Pre-renders sentences with Piper into OGG (mono, Vorbis) - old phones have no usable TTS.
As a module: speak.render([(text, path.ogg), ...], voice); run directly it renders the
generic prompts of the app into app/res/raw (English) and app/res/raw-sk (Slovak).
Voices live in tools/voice/<name>.onnx (+ .onnx.json), see README."""
import os, shutil, subprocess, sys, tempfile, wave

HERE = os.path.dirname(os.path.abspath(__file__))
_voices = {}


def _v(name):
    if name not in _voices:
        from piper import PiperVoice
        _voices[name] = PiperVoice.load(os.path.join(HERE, 'voice', name + '.onnx'))
    return _voices[name]


def render(items, voice, force=False):
    """items: [(text, out.ogg)]; skips existing files with the same text (a .txt file next to them)."""
    n = 0
    for text, out in items:
        meta = out + '.txt'
        if not force and os.path.exists(out) and os.path.exists(meta) and open(meta, encoding='utf-8').read() == text:
            continue
        os.makedirs(os.path.dirname(out) or '.', exist_ok=True)
        with tempfile.NamedTemporaryFile(suffix='.wav', delete=False) as tmp:
            wav = tmp.name
        with wave.open(wav, 'wb') as w:
            _v(voice).synthesize_wav(text, w)
        # a bit of silence at the start (MediaPlayer on the Ace sometimes cuts off the first ms), normalized loudness
        subprocess.run(['ffmpeg', '-v', 'error', '-y', '-i', wav, '-af', 'adelay=150,loudnorm=I=-14:TP=-1',
                        '-ac', '1', '-ar', '22050', '-c:a', 'libvorbis', '-q:a', '3', out], check=True)
        os.unlink(wav)
        open(meta, 'w', encoding='utf-8').write(text)
        n += 1
    return n


# generic prompts of the app: resource name -> text per language
GENERIC = {
    'off_route': ('Careful, you left the route.', 'Pozor, zišiel si z trasy.'),
    'back_on_route': ('You are back on the route.', 'Si späť na trase.'),
    'wrong_direction': ('Careful, you are going against the direction of the route.', 'Pozor, ideš opačným smerom ako trasa.'),
    'approaching_point': ('Approaching point', 'Blížiš sa k bodu'),
    'at_point': ('You are at point', 'Si pri bode'),
    'point_skipped': ('You skipped point', 'Vynechal si bod'),
    'gps_lost': ('GPS signal lost.', 'Stratil sa signál GPS.'),
    'gps_ok': ('GPS signal is back.', 'Signál GPS je späť.'),
    'low_battery': ('Low battery.', 'Slabá batéria.'),
    'not_charging': ('Careful, the phone is not charging.', 'Pozor, telefón sa nenabíja.'),
    'charging': ('The phone is charging.', 'Telefón sa nabíja.'),
    'ride_restored': ('Ride recording restored.', 'Záznam jazdy bol obnovený.'),
    'task': ('Task.', 'Úloha.'),
}
VOICES = {'en': 'en_US-lessac-medium', 'sk': 'sk_SK-lili-medium'}

if __name__ == '__main__':
    for i, (lang, res) in enumerate((('en', 'raw'), ('sk', 'raw-sk'))):
        raw = os.path.join(HERE, '..', 'app', 'res', res)
        tmpdir = os.path.join(HERE, 'data', 'raw_meta', lang)
        items = [(t[i], os.path.join(tmpdir, k + '.ogg')) for k, t in GENERIC.items()]
        print(lang, 'rendered', render(items, VOICES[lang]))
        # only .ogg into res/raw* (aapt would reject the .txt next to it - names must be unique)
        os.makedirs(raw, exist_ok=True)
        for k in GENERIC:
            shutil.copy(os.path.join(tmpdir, k + '.ogg'), os.path.join(raw, k + '.ogg'))
        print(sorted(os.listdir(raw)))
