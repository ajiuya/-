#!/usr/bin/env python3
"""Render an HTML preview from the actual Android vector XML resources."""
import os
import re
import xml.etree.ElementTree as ET

ROOT = os.path.dirname(os.path.abspath(__file__))
RES = os.path.normpath(os.path.join(ROOT, "..", "app", "src", "main", "res"))
A = "{http://schemas.android.com/apk/res/android}"
APT = "{http://schemas.android.com/aapt}"


def color_attr(value):
    # Android colors are #AARRGGBB or #RRGGBB.
    v = value.lstrip("#")
    if len(v) == 8:
        return "#" + v[2:], int(v[:2], 16) / 255.0
    return "#" + v, 1.0


_gid = 0


def grad_svg(el):
    global _gid
    _gid += 1
    gid = f"g{_gid}"
    typ = el.get(A + "type", "linear")
    stops = "".join(
        f'<stop offset="{it.get(A + "offset")}" stop-color="{color_attr(it.get(A + "color"))[0]}" '
        f'stop-opacity="{color_attr(it.get(A + "color"))[1]:.3f}" />'
        for it in el if it.tag.endswith("item")
    )
    if typ == "radial":
        d = (f'<radialGradient id="{gid}" gradientUnits="userSpaceOnUse" '
             f'cx="{el.get(A + "centerX")}" cy="{el.get(A + "centerY")}" '
             f'r="{el.get(A + "gradientRadius")}">{stops}</radialGradient>')
    else:
        d = (f'<linearGradient id="{gid}" gradientUnits="userSpaceOnUse" '
             f'x1="{el.get(A + "startX")}" y1="{el.get(A + "startY")}" '
             f'x2="{el.get(A + "endX")}" y2="{el.get(A + "endY")}">{stops}</linearGradient>')
    return gid, d


def vector_to_svg(path):
    tree = ET.parse(path)
    out = []
    defs = []
    for p in tree.getroot():
        tag = p.tag.split("}")[-1]
        attrs = [f'd="{p.get(A + "pathData")}"']
        for attr, svg_attr in (("fillColor", "fill"), ("strokeColor", "stroke")):
            val = p.get(A + attr)
            if val:
                c, a = color_attr(val)
                attrs.append(f'{svg_attr}="{c}"')
                if a < 1:
                    attrs.append(f'{svg_attr}-opacity="{a:.3f}"')
            else:
                for child in p:
                    if child.tag == APT + "attr" and child.get("name") == "android:" + attr:
                        g = child[0]
                        gid, gd = grad_svg(g)
                        defs.append(gd)
                        attrs.append(f'{svg_attr}="url(#{gid})"')
        if p.get(A + "strokeWidth"):
            attrs.append(f'stroke-width="{p.get(A + "strokeWidth")}"')
        if p.get(A + "strokeLineCap"):
            attrs.append(f'stroke-linecap="{p.get(A + "strokeLineCap")}"')
        if p.get(A + "strokeLineJoin"):
            attrs.append(f'stroke-linejoin="{p.get(A + "strokeLineJoin")}"')
        out.append(f'<path {" ".join(attrs)} />')
    return defs, out


def build_svg():
    bg_defs, bg = vector_to_svg(os.path.join(RES, "drawable", "ic_launcher_background.xml"))
    fg_defs, fg = vector_to_svg(os.path.join(RES, "drawable", "ic_launcher_foreground.xml"))
    mono_defs, mono = vector_to_svg(os.path.join(RES, "drawable", "ic_launcher_monochrome.xml"))
    defs = "".join(bg_defs + fg_defs)
    full = f'<symbol id="icon" viewBox="0 0 108 108"><defs>{defs}</defs>{"".join(bg)}{"".join(fg)}</symbol>'
    mono_sym = f'<symbol id="mono" viewBox="0 0 108 108"><defs>{"".join(mono_defs)}</defs>{"".join(mono)}</symbol>'
    return full, mono_sym


def main():
    full, mono = build_svg()
    html = f'''<!doctype html>
<meta charset="utf-8">
<title>阿九工作台 新图标预览（来自实际资源 XML）</title>
<style>
  html,body{{margin:0;padding:0;background:#10141b;color:#e6eef7;font-family:sans-serif}}
  .wrap{{width:980px;padding:36px 44px 40px;box-sizing:border-box}}
  h1{{font-size:24px;margin:0 0 6px}}
  .sub{{color:#8da2b8;font-size:13px;margin:0 0 26px}}
  .row{{display:flex;gap:28px;align-items:flex-end;margin-bottom:26px}}
  .item{{text-align:center}}
  .item span{{display:block;font-size:12px;color:#8da2b8;margin-top:8px}}
  .masked{{clip-path:circle(50% at 50% 50%)}}
  .squircle{{clip-path:inset(0 round 22%)}}
  .tint{{filter:brightness(0) invert(1)}}
  .mono{{background:#26313f;border-radius:50%;padding:0}}
  .mono svg{{color:#d7e8ff}}
  .cell{{background:#1a2130;border:1px solid #293345;border-radius:20px;padding:22px}}
  .grid{{display:grid;grid-template-columns:repeat(4,1fr);gap:20px}}
  .grid .item span{{font-size:11px}}
</style>
<svg width="0" height="0" style="position:absolute;overflow:hidden">
{full}
{mono}
</svg>
<div class="wrap">
  <h1>阿九工作台 新图标 · 实际资源 XML 渲染</h1>
  <div class="sub">ic_launcher_foreground.xml + ic_launcher_background.xml（背景渐变 + 前景 66dp 安全圆内容）</div>
  <div class="row">
    <div class="item"><svg width="230" height="230" viewBox="0 0 108 108"><use href="#icon"/></svg><span>完整方形（108dp 自适应层内容）</span></div>
    <div class="item"><svg class="masked" width="230" height="230" viewBox="0 0 108 108"><use href="#icon"/></svg><span>圆形蒙版</span></div>
    <div class="item"><svg class="squircle" width="230" height="230" viewBox="0 0 108 108"><use href="#icon"/></svg><span>圆角方形蒙版</span></div>
  </div>
  <div class="grid">
    <div class="cell item"><svg class="masked" width="96" height="96" viewBox="0 0 108 108"><use href="#icon"/></svg><span>96（xxhdpi 实际大小）</span></div>
    <div class="cell item"><svg class="masked" width="72" height="72" viewBox="0 0 108 108"><use href="#icon"/></svg><span>72</span></div>
    <div class="cell item"><svg class="masked" width="48" height="48" viewBox="0 0 108 108"><use href="#icon"/></svg><span>48</span></div>
    <div class="cell item"><svg class="masked" width="32" height="32" viewBox="0 0 108 108"><use href="#icon"/></svg><span>32</span></div>
  </div>
  <div class="row" style="margin-top:26px">
    <div class="item"><div class="mono" style="width:150px;height:150px;display:flex;align-items:center;justify-content:center;background:#2a3444"><svg width="104" height="104" viewBox="0 0 108 108" style="color:#d7e8ff"><use href="#mono"/></svg></div><span>单色主题图标（Android 13 主题图标）</span></div>
    <div class="item"><div class="mono" style="width:96px;height:96px;display:flex;align-items:center;justify-content:center;background:#2a3444"><svg width="66" height="66" viewBox="0 0 108 108" style="color:#d7e8ff"><use href="#mono"/></svg></div><span>单色小尺寸</span></div>
  </div>
</div>
'''
    with open(os.path.join(ROOT, "applied_preview.html"), "w") as f:
        f.write(html)
    print("wrote applied_preview.html")


if __name__ == "__main__":
    main()
