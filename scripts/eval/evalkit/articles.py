"""Turns docs/articles/*.md into the pages of docs/evals/articles, with the look of the report.

It reads only the Markdown those articles use: headings, paragraphs, fenced code, tables, flat lists and inline marks.
"""
import html
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
SOURCES = ROOT / "docs/articles"
PAGES = ROOT / "docs/evals/articles"
STYLE = Path(__file__).with_name("report.css")

EXTRA_CSS = """body { display: block; }
main { max-width: 820px; margin: 0 auto; padding: 24px 20px 80px; font-size: 16.5px; line-height: 1.65; }
main h1 { font-size: clamp(27px, 3.4vw, 38px); line-height: 1.15; letter-spacing: -.02em; margin: 24px 0 12px; text-wrap: balance; }
main h2 { font-size: 21px; line-height: 1.3; margin: 36px 0 10px; text-wrap: balance; }
main table { width: 100%; margin: 0 0 16px; }
main pre { border: 1px solid var(--line); white-space: pre; overflow-x: auto; }
code { font-family: ui-monospace, Consolas, monospace; font-size: .88em; }
pre code { font-size: 13.5px; line-height: 1.5; }
.back { font-size: 14px; }
"""


def inline(text):
    parts = text.split("`")
    for i, part in enumerate(parts):
        part = html.escape(part, quote=False)
        if i % 2:
            parts[i] = f"<code>{part}</code>"
            continue
        part = re.sub(r"\[([^\]]+)\]\(([^)\s]+)\)", link, part)
        part = re.sub(r"\*\*(.+?)\*\*", r"<strong>\1</strong>", part)
        parts[i] = re.sub(r"(?<!\*)\*([^*\s][^*]*)\*", r"<em>\1</em>", part)
    return "".join(parts)


def link(match):
    text, url = match.groups()
    if "://" not in url:
        url = re.sub(r"\.md$", ".html", url)
    return f'<a href="{html.escape(url)}">{text}</a>'


def cells(line, tag):
    return "<tr>" + "".join(f"<{tag}>{inline(c.strip())}</{tag}>" for c in line.strip().strip("|").split("|")) + "</tr>"


def body(markdown):
    lines = markdown.splitlines()
    out, i = [], 0

    def take(pattern):
        nonlocal i
        taken = []
        while i < len(lines) and re.match(pattern, lines[i]):
            taken.append(lines[i])
            i += 1
        return taken

    while i < len(lines):
        line = lines[i]
        heading = re.match(r"(#{1,3}) (.*)", line)
        item = re.match(r"(-|\d+\.) ", line)
        if not line.strip():
            i += 1
        elif line.startswith("```"):
            i += 1
            code = take(r"(?!```)")
            i += 1
            out.append(f"<pre><code>{html.escape(chr(10).join(code), quote=False)}</code></pre>")
        elif heading:
            level = len(heading[1])
            out.append(f"<h{level}>{inline(heading[2])}</h{level}>")
            i += 1
        elif line.startswith("|"):
            head, _, *rows = take(r"\|")
            out.append(f'<div class="scroll"><table><thead>{cells(head, "th")}</thead><tbody>'
                       f'{"".join(cells(r, "td") for r in rows)}</tbody></table></div>')
        elif item:
            tag = "ul" if item[1] == "-" else "ol"
            marker = r"- " if tag == "ul" else r"\d+\. "
            entries = []
            while i < len(lines) and re.match(marker, lines[i]):
                first = re.sub("^" + marker, "", lines[i])
                i += 1
                entries.append(" ".join([first, *(x.strip() for x in take(r"\s+\S"))]))
            out.append(f"<{tag}>{''.join(f'<li>{inline(e)}</li>' for e in entries)}</{tag}>")
        else:
            out.append(f"<p>{inline(' '.join(take(r'(?!```|#|[|]|- |\d+[.] )(?=.*\S)')))}</p>")
    return "\n".join(out)


def page(source):
    markdown = source.read_text(encoding="utf-8")
    spanish = source.name.endswith(".es.md")
    lang, back = ("es", "Informe de evaluación") if spanish else ("en", "Evaluation report")
    title = html.escape(re.match(r"# (.*)", markdown)[1].replace("`", ""))
    return f"""<!DOCTYPE html>
<html lang="{lang}">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>{title}</title>
<style>
{STYLE.read_text(encoding="utf-8")}{EXTRA_CSS}</style>
</head>
<body>
<main>
<p class="back"><a href="../index.html">← {back}</a></p>
{body(markdown)}
</main>
</body>
</html>
"""


def pages():
    return {source.stem + ".html": page(source) for source in sorted(SOURCES.glob("*.md"))}


def publish():
    PAGES.mkdir(parents=True, exist_ok=True)
    for name, text in pages().items():
        (PAGES / name).write_text(text, encoding="utf-8", newline="\n")


if __name__ == "__main__":
    publish()
