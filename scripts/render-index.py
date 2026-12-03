"""Write the app list from apps.json into index.html as plain links, so search engines see them without running JavaScript.
Run from the repo root after editing apps.json: python3 scripts/render-index.py"""
import json, html
apps = sorted(json.load(open('apps.json', encoding='utf-8')), key=lambda a: a['date'], reverse=True)
hue = lambda s: sum(ord(c) for c in s) % 360
cards = ''.join(
    f'<a class="card" href="{html.escape(a["slug"])}/"><span class="ic" style="background:hsl({hue(a["slug"])} 65% 50%)">{html.escape(a["name"][0])}</span>'
    f'<h2>{html.escape(a["name"])}</h2><p>{html.escape(a["desc"])}</p><small>{html.escape(a["date"])}</small></a>\n'
    for a in apps)
count = f'{len(apps)} tool' + ('' if len(apps) == 1 else 's')
s = open('index.html', encoding='utf-8').read()
a, b = s.index('<!--apps-->') + len('<!--apps-->'), s.index('<!--/apps-->')
s = s[:a] + '\n' + cards + s[b:]
a, b = s.index('<p class="count" id="count">') + len('<p class="count" id="count">'), s.index('</p><div class="grid"')
s = s[:a] + count + s[b:]
open('index.html', 'w', encoding='utf-8').write(s)
print(count)
