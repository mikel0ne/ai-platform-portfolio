# /// script
# requires-python = ">=3.13"
# dependencies = ["pillow"]
# ///
"""Renders a Claude Code stream-json transcript as a terminal-style GIF with headless Chrome.

Usage: python render-transcript.py <session.jsonl> <question> <out.gif> [<chrome.exe>]
Shows the question, every tool call and the assistant's text as recorded, one step per frame. Tool results are
collapsed, except the diagnose_pod dossier, which is trimmed to the fields that explain the failure.
"""
import html
import json
import re
import subprocess
import sys
import tempfile
from pathlib import Path

from PIL import Image

WIDTH = 900
CHROME = r'C:\Program Files\Google\Chrome\Application\chrome.exe'

PAGE = """<!doctype html><meta charset="utf-8"><style>
body {{ margin: 0; background: #16161a; color: #d6d6d6; font: 14px/1.5 'Cascadia Mono', Consolas, monospace; }}
main {{ padding: 20px 26px 24px; }}
header {{ color: #8b8b93; border-bottom: 1px solid #34343c; padding-bottom: 10px; margin-bottom: 14px; }}
p {{ margin: 0 0 10px; white-space: pre-wrap; }}
.question {{ background: #2a2a31; padding: 8px 12px; border-radius: 4px; }}
.hidden {{ visibility: hidden; }}
.excerpt {{ margin: 4px 0 10px 26px; color: #b4b4bc; font-size: 13px; }}
.call {{ margin: 0; }} .call b {{ color: #6cc070; }} .result {{ color: #8b8b93; margin-bottom: 8px; }}
pre {{ margin: 0 0 10px; padding: 8px 12px; background: #202026; border-radius: 4px; white-space: pre-wrap; }}
code {{ color: #a9b8ff; font: inherit; }} strong {{ color: #fff; }}
</style><main>{body}</main>
<script>document.title = 'h=' + document.querySelector('main').offsetHeight</script>"""


def inline(text):
    text = re.sub(r'`([^`]+)`', r'<code>\1</code>', html.escape(text, quote=False))
    return re.sub(r'\*\*([^*]+)\*\*', r'<strong>\1</strong>', text)


def markdown(text):
    out = []
    for i, part in enumerate(re.split(r'^[ \t]*```\w*[ \t]*$', text, flags=re.M)):
        if i % 2:
            lines = part.strip('\n').split('\n')
            indent = min(len(line) - len(line.lstrip()) for line in lines if line.strip())
            out.append(f'<pre>{html.escape(chr(10).join(line[indent:] for line in lines), quote=False)}</pre>')
        else:
            out += [f'<p>{inline(block)}</p>' for block in re.split(r'\n\s*\n', part.strip('\n')) if block.strip()]
    return ''.join(out)


def excerpt(result):
    data = json.loads(result)['data']
    containers = [{k: c[k] for k in ('name', 'restarts', 'state', 'stateReason')} for c in data['containers']]
    fields = [f'"{k}": {json.dumps(data[k])}' for k in ('ready', 'reason')]
    fields.append(f'"containers": {json.dumps(containers)}')
    lines = ['…', *(f'{field},' for field in fields), '…', '"logs":',
             *(f'  {line}' for line in data['logs'].strip().split('\n'))]
    return f'<pre class="excerpt">{html.escape(chr(10).join(lines), quote=False)}</pre>'


def results(events):
    found = {}
    for event in events:
        if event['type'] == 'user':
            for block in event['message']['content']:
                if block['type'] == 'tool_result':
                    content = block['content']
                    found[block['tool_use_id']] = content if isinstance(content, str) else content[0]['text']
    return found


def steps(events, question):
    """(milliseconds on screen, html) for each thing that appears."""
    outputs = results(events)
    out = [(1800, f'<p class="question">&gt; {html.escape(question)}</p>')]
    for event in events:
        if event['type'] != 'assistant':
            continue
        for block in event['message']['content']:
            if block['type'] == 'text':
                out.append((12000, markdown(block['text'])))
            elif block['type'] == 'tool_use':
                args = ', '.join(f'{k}: {json.dumps(v)}' for k, v in block['input'].items())
                name = block['name'].removeprefix('mcp__autoops__')
                call = f'<p class="call"><b>●</b> autoops - {name} (MCP)({html.escape(args)})</p>'
                if name == 'diagnose_pod':
                    out.append((5000, f'{call}<p class="result" style="margin:0">  ⎿ result (trimmed)</p>'
                                      f'{excerpt(outputs[block["id"]])}'))
                else:
                    out.append((900, f'{call}<p class="result">  ⎿ result received</p>'))
    return out


def header(events):
    model = next(e['message']['model'] for e in events if e['type'] == 'assistant')
    return f'<header>Claude Code · {model} · MCP server: autoops (read-only)</header>'


def chrome(binary, *args):
    return subprocess.run([binary, '--headless', '--disable-gpu', '--hide-scrollbars', *args],
                          capture_output=True, check=True).stdout.decode('utf-8', 'replace')


def main(session, question, gif, binary=CHROME):
    events = [json.loads(line) for line in Path(session).read_text(encoding='utf-8-sig').splitlines() if line]
    shown = steps(events, question)
    frames = []
    with tempfile.TemporaryDirectory() as tmp:
        page = Path(tmp, 'transcript.html')
        profile = f'--user-data-dir={Path(tmp, "profile")}'

        def write(visible):
            blocks = ''.join(f'<div{"" if i < visible else " class=hidden"}>{block}</div>'
                             for i, (_, block) in enumerate(shown))
            page.write_text(PAGE.format(body=header(events) + blocks), encoding='utf-8')

        write(len(shown))
        height = re.search(r'<title>h=(\d+)', chrome(binary, profile, f'--window-size={WIDTH},800',
                                                     '--dump-dom', page.as_uri())).group(1)
        for visible in range(1, len(shown) + 1):
            write(visible)
            png = Path(tmp, f'{visible}.png')
            chrome(binary, profile, f'--window-size={WIDTH},{height}', f'--screenshot={png}', page.as_uri())
            frames.append(Image.open(png).convert('RGB').quantize(colors=128, dither=Image.Dither.NONE))
    frames[0].save(gif, save_all=True, append_images=frames[1:], duration=[ms for ms, _ in shown],
                   loop=0, optimize=True, disposal=1)


if __name__ == '__main__':
    main(*sys.argv[1:])
