#!/usr/bin/env python3
"""Renders the annotated test pages like the phone shows them and records the ground truth.

For every page x theme x zoom x scroll position: a 1080-pixel-wide screenshot of one screen (like a
real screenshot: sticky bars, lines cut at the edges) and, from the DOM, the box of every character
of every element marked data-pii="kind" (must be masked) or data-safe (must stay readable), plus
whether something else covers it there.

    render.py OUT_DIR [--chrome PATH] [--pages DIR]
"""
import argparse
import asyncio
import json
import os
import pathlib

from playwright.async_api import async_playwright

THEMES = ["", "theme-note", "theme-dark", "theme-gradient"]
ZOOMS = [1.0, 1.15]
SCREEN_W, SCREEN_H, DPR = 1080, 2400, 2.75  # Xiaomi 13

TRUTH_JS = r"""
() => {
  const dpr = window.devicePixelRatio;
  const out = [];
  const shows = (el, x, y) => {
    if (x < 0 || y < 0 || x >= innerWidth || y >= innerHeight) return false;
    const e = document.elementFromPoint(x, y);
    return !!e && (e === el || el.contains(e) || e.contains(el));
  };
  for (const el of document.querySelectorAll('[data-pii],[data-safe]')) {
    const kind = el.dataset.pii || 'safe';
    if (el.tagName === 'CANVAS') {
      const r = el.getBoundingClientRect();
      out.push({kind, canvas: true, linear: el.id === 'barcodeCanvas' || 'linear' in el.dataset,
                rect: [r.left * dpr, r.top * dpr, r.right * dpr, r.bottom * dpr],
                occluded: !shows(el, (r.left + r.right) / 2, (r.top + r.bottom) / 2)});
      continue;
    }
    const walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT);
    let node;
    while ((node = walker.nextNode())) {
      for (let i = 0; i < node.length; i++) {
        const ch = node.data[i];
        if (/\s/.test(ch)) continue;
        const range = document.createRange();
        range.setStart(node, i);
        range.setEnd(node, i + 1);
        const rects = range.getClientRects();
        if (!rects.length) continue;
        const r = rects[0];
        const cx = (r.left + r.right) / 2, cy = (r.top + r.bottom) / 2;
        const el2 = node.parentElement;
        // partly under something (a sticky bar): only the visible rows count; under 60% visible it is
        // reported, not scored
        let top = null, bottom = null;
        for (let k = 0; k < 10; k++) {
          const y = r.top + (r.bottom - r.top) * (k + 0.5) / 10;
          if (shows(el2, cx, y)) { if (top === null) top = k; bottom = k + 1; }
        }
        const vis = top === null ? 0 : (bottom - top) / 10;
        const vt = top === null ? r.top : r.top + (r.bottom - r.top) * top / 10;
        const vb = top === null ? r.bottom : r.top + (r.bottom - r.top) * bottom / 10;
        out.push({kind, ch, rect: [r.left * dpr, vt * dpr, r.right * dpr, vb * dpr],
                  occluded: !shows(el2, cx, cy), partial: vis < 0.6});
      }
    }
  }
  return out;
}
"""


FONT_DIRS = ["/usr/share/fonts/opentype/noto", "/usr/share/fonts/truetype/dejavu", "/usr/share/fonts/truetype/liberation"]


def font_env(out):
    """Only Noto CJK, DejaVu and Liberation, so a page lays out the same here and on CI (whatever
    else a machine has installed changes the fallback fonts, line breaks and scroll positions)."""
    dirs = [d for d in FONT_DIRS if os.path.isdir(d)]
    if not dirs:
        return {}
    conf = out / "fonts.conf"
    conf.write_text('<?xml version="1.0"?><!DOCTYPE fontconfig SYSTEM "fonts.dtd"><fontconfig>'
                    + "".join(f"<dir>{d}</dir>" for d in dirs)
                    + f"<cachedir>{out / 'fontcache'}</cachedir></fontconfig>")
    return {"FONTCONFIG_FILE": str(conf)}


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("out")
    ap.add_argument("--chrome", default=os.environ.get("CHROME_PATH", ""))
    ap.add_argument("--pages", default=str(pathlib.Path(__file__).parent / "pages"))
    ap.add_argument("--scrolls", type=int, default=4)
    ap.add_argument("--zooms", default=",".join(str(z) for z in ZOOMS), help="comma-separated page zoom levels")
    a = ap.parse_args()
    out = pathlib.Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    cases = []
    async with async_playwright() as p:
        kw = {"args": ["--no-sandbox", "--font-render-hinting=none"], "env": {**os.environ, **font_env(out)}}
        if a.chrome:
            kw["executable_path"] = a.chrome
        browser = await p.chromium.launch(**kw)
        ctx = await browser.new_context(viewport={"width": round(SCREEN_W / DPR), "height": round(SCREEN_H / DPR)},
                                        device_scale_factor=SCREEN_W / round(SCREEN_W / DPR), is_mobile=True, has_touch=True)
        page = await ctx.new_page()
        for html in sorted(pathlib.Path(a.pages).glob("*.html")):
            await page.goto(html.resolve().as_uri())
            await page.wait_for_timeout(200)
            for theme in THEMES:
                for zoom in [float(z) for z in a.zooms.split(",")]:
                    await page.evaluate("([t, z]) => { document.body.className = t; document.body.style.zoom = z; window.scrollTo(0, 0); }", [theme, zoom])
                    await page.wait_for_timeout(100)
                    total = await page.evaluate("document.documentElement.scrollHeight")
                    view = await page.evaluate("innerHeight")
                    n = max(1, a.scrolls)
                    ys = sorted({round(i * max(0, total - view) / max(1, n - 1)) for i in range(n)})
                    for y in ys:
                        await page.evaluate(f"window.scrollTo(0, {y})")
                        await page.wait_for_timeout(80)
                        name = f"{html.stem}_{theme or 'white'}_z{int(zoom * 100)}_y{y}"
                        await page.screenshot(path=str(out / f"{name}.png"))
                        truth = await page.evaluate(TRUTH_JS)
                        (out / f"{name}.truth.json").write_text(json.dumps(truth, ensure_ascii=False))
                        cases.append(name)
        await browser.close()
    (out / "cases.json").write_text(json.dumps(cases))
    print(f"rendered {len(cases)} screens into {out}")


asyncio.run(main())
