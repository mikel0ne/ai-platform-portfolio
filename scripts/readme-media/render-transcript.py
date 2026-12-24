"""Renders a Claude Code stream-json transcript as a terminal-style PNG with headless Chrome.

Usage: python render-transcript.py <session.jsonl> <question> <out.png> [<chrome.exe>]
Shows the question, every tool call and the assistant's text as recorded; tool results are collapsed.
"""
import html
import json
import re
import subprocess
import sys
import tempfile
from pathlib import Path

WIDTH = 900
CHROME = r'C:\Program Files\Google\Chrome\Application\chrome.exe'

PAGE = """<!doctype html><meta charset="utf-8"><style>
body {{ margin: 0; background: #16161a; color: #d6d6d6; font: 14px/1.5 'Cascadia Mono', Consolas, monospace; }}
main {{ padding: 20px 26px 24px; }}
header {{ color: #8b8b93; border-bottom: 1px solid #34343c; padding-bottom: 10px; margin-bottom: 14px; }}
p {{ margin: 0 0 10px; white-space: pre-wrap; }}
.question {{ background: #2a2a31; padding: 8px 12px; border-radius: 4px; }}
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


def body(events, question):
    model = next(e['message']['model'] for e in events if e['type'] == 'assistant')
    out = [f'<header>Claude Code · {model} · MCP server: autoops (read-only)</header>',
           f'<p class="question">&gt; {html.escape(question)}</p>']
    for event in events:
        if event['type'] != 'assistant':
            continue
        for block in event['message']['content']:
            if block['type'] == 'text':
                out.append(markdown(block['text']))
            elif block['type'] == 'tool_use':
                args = ', '.join(f'{k}: {json.dumps(v)}' for k, v in block['input'].items())
                name = block['name'].removeprefix('mcp__autoops__')
                out.append(f'<p class="call"><b>●</b> autoops - {name} (MCP)({html.escape(args)})</p>'
                           '<p class="result">  ⎿ result received</p>')
    return ''.join(out)


def chrome(binary, *args):
    return subprocess.run([binary, '--headless', '--disable-gpu', '--hide-scrollbars', *args],
                          capture_output=True, check=True).stdout.decode('utf-8', 'replace')


def main(session, question, png, binary=CHROME):
    events = [json.loads(line) for line in Path(session).read_text(encoding='utf-8-sig').splitlines() if line]
    with tempfile.TemporaryDirectory() as tmp:
        page = Path(tmp, 'transcript.html')
        page.write_text(PAGE.format(body=body(events, question)), encoding='utf-8')
        profile = f'--user-data-dir={Path(tmp, "profile")}'
        height = re.search(r'<title>h=(\d+)', chrome(binary, profile, f'--window-size={WIDTH},800',
                                                     '--dump-dom', page.as_uri())).group(1)
        chrome(binary, profile, f'--window-size={WIDTH},{height}', '--force-device-scale-factor=2',
               f'--screenshot={Path(png).resolve()}', page.as_uri())


if __name__ == '__main__':
    main(*sys.argv[1:])
