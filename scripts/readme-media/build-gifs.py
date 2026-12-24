# /// script
# requires-python = ">=3.13"
# dependencies = ["pillow"]
# ///
"""Builds the README GIFs from the PNGs written by l1-shots.mjs and autoops-shots.mjs.

Usage: python build-gifs.py <shots-dir> <out-dir>
A Langfuse trace screenshot taken by hand in the browser pane is appended to the search GIF when it is in
<shots-dir> as langfuse-autoops-trace.jpg.
"""
import sys
from pathlib import Path

from PIL import Image

shots, out = sys.argv[1], sys.argv[2]
WIDTH = 760
CHAT_BOX = (180, 90, 1320, 960)


def frame(name, box=None):
    im = Image.open(f'{shots}/{name}').convert('RGB')
    if box:
        im = im.crop(box)
    return im.resize((WIDTH, round(im.height * WIDTH / im.width)), Image.LANCZOS)


def build(path, frames):
    height = max(f.height for _, f in frames)
    padded = []
    for duration, f in frames:
        canvas = Image.new('RGB', (WIDTH, height), (255, 255, 255))
        canvas.paste(f, (0, 0))
        padded.append((duration, canvas))
    # per-frame palettes: one shared palette turns the blue and green of the UI grey
    quantized = [c.quantize(colors=256, method=Image.Quantize.MEDIANCUT, dither=Image.Dither.NONE)
                 for _, c in padded]
    quantized[0].save(path, save_all=True, append_images=quantized[1:],
                      duration=[d for d, _ in padded], loop=0, optimize=True, disposal=1)
    print(path, len(quantized), 'frames')


def has(name):
    return Path(shots, name).is_file()


# Each GIF is built only when its captures are there, so one of them can be recorded again on its own.
if has('tracking-00-start.png'):
    l1 = []
    for scenario in ('tracking', 'cancel', 'jailbreak'):
        for i, (label, ms) in enumerate((('start', 700), ('typed', 1100), ('sent', 700), ('reply', 3500))):
            l1.append((ms, frame(f'{scenario}-{i:02d}-{label}.png', CHAT_BOX)))
    build(f'{out}/l1-copilot-demo.gif', l1)

# diagnose-shots.mjs renders diagnose-scene.html in four steps: question, list_pods, diagnose_pod, conclusion
if has('diagnose-00.png'):
    build(f'{out}/autoops-diagnose-demo.gif', [
        (1200, frame('diagnose-00.png')),
        (2200, frame('diagnose-01.png')),
        (4500, frame('diagnose-02.png')),
        (7000, frame('diagnose-03.png')),
    ])

if has('autoops-01-answer.png'):
    search = [
        (1500, frame('autoops-00-start.png', (255, 0, 1395, 900))),
        (6000, frame('autoops-01-answer.png', (255, 80, 1395, 1570))),
    ]
    if has('langfuse-autoops-trace.jpg'):
        search.append((4000, frame('langfuse-autoops-trace.jpg')))
    build(f'{out}/autoops-search-demo.gif', search)
