#!/usr/bin/env python3
"""Export the guide's camera-screen and editor drawings as standalone SVGs for the README.

GitHub shows a README image as a plain <img>, which loads no stylesheet and no linked files, so this copies
the guide's styles into each SVG, embeds the icons as data URIs and drops the numbered callouts.
Run from the repository root after changing either drawing: python3 guide/readme-figures.py
"""
import base64, os, re

FIGURES = {"guide/user/small-screen.md": "guide/images/readme-camera.svg",
           "guide/user/video.md": "guide/images/readme-slowmo.svg",
           "guide/user/editor.md": "guide/images/readme-editor.svg"}
ICON_COLOUR = {"ui-icon": "#D8D6CE", "ui-amber": "#FF9C00"}  # what lilac.css's filters turn the black icons into
STYLE = """<style>
.xz-body{fill:#1b1b1f;stroke:#8a8a8a;stroke-width:1.2}.xz-glass{fill:#0d0d10}.xz-slot{fill:#3a3a40}
.xz-cam{fill:#26262c;stroke:#4a4a52;stroke-width:1}.xz-key{fill:#2a2830}.xz-key--on{fill:#7550D4}
text{font-family:Roboto,"Helvetica Neue",Arial,sans-serif;font-weight:500}
text.ui-text{fill:#fff;font-size:7px}text.ui-mark{fill:#D3D1C7;font-size:6.7px;letter-spacing:.24px;opacity:.75}
</style>"""


def icon(match, md_dir):
    tag = match.group(0)
    path = os.path.normpath(os.path.join(md_dir, re.search(r'href="([^"]+)"', tag).group(1)))
    colour = ICON_COLOUR["ui-amber" if "ui-amber" in tag else "ui-icon"]
    svg = re.sub(r'"(#000|#000000|black|currentColor)"', f'"{colour}"', open(path).read())
    data = "data:image/svg+xml;base64," + base64.b64encode(svg.encode()).decode()
    return re.sub(r'href="[^"]+"', f'href="{data}"', re.sub(r'\s*class="[^"]*"', "", tag))


for md, out in FIGURES.items():
    svg = re.search(r"<svg.*?</svg>", open(md).read(), re.S).group(0)
    # The numbered callouts belong to the guide's list beside the drawing.
    svg = re.sub(r'<path[^>]*class="key-line"[^>]*/>|<circle[^>]*class="key-dot"[^>]*/>|<text[^>]*class="key-num"[^>]*>.*?</text>', "", svg)
    svg = re.sub(r"<desc([^>]*)>(.*?)</desc>", lambda m: f"<desc{m.group(1)}>" + re.sub(r"\b\d+ ", "", m.group(2).replace(", numbered as in the key below:", ":")) + "</desc>", svg, flags=re.S)
    body = re.search(r'<rect x="([\d.]+)" y="([\d.]+)" width="([\d.]+)" height="([\d.]+)"[^>]*class="xz-body"', svg)
    x, y, w, h = (float(v) for v in body.groups())
    pad = 4  # room for the side keys and the outline
    svg = re.sub(r'<svg[^>]*>', f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="{x - pad} {y - pad} {w + 2 * pad} {h + 2 * pad}" '
                 f'width="{round((w + 2 * pad) * 1.2)}" role="img" aria-labelledby="{svg.split("aria-labelledby=")[1].split(chr(34))[1]}">' + STYLE, svg, 1)
    svg = re.sub(r'<image[^>]*href="\.\./icons/[^"]+"[^>]*/>', lambda m: icon(m, os.path.dirname(md)), svg)
    assert "../icons/" not in svg and "class=\"key-" not in svg, out
    open(out, "w").write(svg + "\n")
    print(out, len(svg))
