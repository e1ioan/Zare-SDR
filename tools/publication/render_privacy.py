#!/usr/bin/env python3
"""Render the root privacy policy for GitHub Pages and offline in-app reading."""
from pathlib import Path
import argparse
import html
import re

ROOT = Path(__file__).resolve().parents[2]
TOKEN = re.compile(r'\[([^\]]+)\]\((https://[^\s)]+|mailto:[^\s)]+)\)|`([^`]+)`')


def inline(value):
    parts = []
    start = 0
    for match in TOKEN.finditer(value):
        parts.append(html.escape(value[start:match.start()]))
        if match.group(3) is not None:
            parts.append('<code>' + html.escape(match.group(3)) + '</code>')
        else:
            parts.append('<a href="' + html.escape(match.group(2), quote=True) + '">' + html.escape(match.group(1)) + '</a>')
        start = match.end()
    parts.append(html.escape(value[start:]))
    return ''.join(parts)


def render(markdown):
    blocks = []
    in_list = False
    for block in markdown.strip().split('\n\n'):
        lines = block.splitlines()
        is_list = all(line.startswith('- ') for line in lines)
        if in_list and not is_list:
            blocks.append('</ul>')
            in_list = False
        if is_list:
            if not in_list:
                blocks.append('<ul>')
                in_list = True
            blocks.extend('<li>' + inline(line[2:]) + '</li>' for line in lines)
        elif block.startswith('## '):
            blocks.append('<h2>' + inline(block[3:]) + '</h2>')
        elif block.startswith('# '):
            blocks.append('<h1>' + inline(block[2:]) + '</h1>')
        else:
            blocks.append('<p>' + inline(' '.join(lines)) + '</p>')
    if in_list:
        blocks.append('</ul>')
    return '\n'.join(blocks)


def without_comments(markdown):
    """Drop HTML comments (source notes and component markers); they never reach readers."""
    markdown = re.sub(r'(?m)^[ \t]*<!--.*?-->[ \t]*(?:\n|\Z)', '', markdown, flags=re.DOTALL)
    markdown = re.sub(r'[ \t]*<!--.*?-->', '', markdown, flags=re.DOTALL)
    return re.sub(r'\n{3,}', '\n\n', markdown)


def outputs():
    policy = without_comments((ROOT / 'PRIVACY.md').read_text(encoding='utf-8'))
    page = '''<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="description" content="Privacy policy for the Zare Android SDR app.">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
<title>Zare Privacy Policy</title>
<style>
:root { color-scheme: light dark; }
body { max-width: 780px; margin: 32px auto; padding: 0 20px 32px; font: 17px/1.65 system-ui, sans-serif; }
h1, h2 { line-height: 1.25; }
h2 { margin-top: 1.6em; }
li { margin-bottom: .65em; }
a { color: light-dark(#1455a0, #8fc7ff); overflow-wrap: anywhere; }
code { font-size: .9em; }
</style>
</head>
<body>
<main>
''' + render(policy) + '\n</main>\n</body>\n</html>\n'
    plain = re.sub(r'^#{1,2} ', '', policy, flags=re.MULTILINE)
    plain = TOKEN.sub(lambda m: m.group(3) if m.group(3) is not None else m.group(1) + ' (' + m.group(2) + ')', plain)
    return {ROOT / 'privacy.html': page, ROOT / 'app/src/main/assets/privacy.txt': plain}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--check', action='store_true', help='Fail if generated files are stale')
    args = parser.parse_args()
    for path, value in outputs().items():
        if args.check:
            if not path.is_file() or path.read_text(encoding='utf-8') != value:
                raise SystemExit('Stale privacy copy: ' + str(path.relative_to(ROOT)))
        else:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(value, encoding='utf-8')
    print('Privacy HTML and offline app copy ' + ('verified' if args.check else 'generated'))


if __name__ == '__main__':
    main()
