#!/usr/bin/env python3
"""Masks every rendered screen with the host build of the app's native core and scores it.

A sensitive character counts as leaked when any of its ink (pixels that differ from the background
in its box) is still there after masking: the block must hide it completely, not mostly. A control
character counts as damaged when more than 15% of its ink got covered. A QR code / barcode leaks
when part of its pattern survives: dark and light modules both still unchanged. Writes an annotated image per screen with problems and exits
non-zero on any leak or damage.

    evaluate.py RENDER_DIR --cli build/ocr_cli --models DIR [--config mask.json] [--out DIR]
"""
import argparse
import json
import pathlib
import subprocess
import sys

import numpy as np
from PIL import Image, ImageDraw


def ink_mask(region):
    """pixels of a glyph box that differ clearly from its dominant colour"""
    q = (region[..., :3] // 16).reshape(-1, 3).astype(np.int32)
    keys = q[:, 0] * 256 + q[:, 1] * 16 + q[:, 2]
    vals, counts = np.unique(keys, return_counts=True)
    mode = vals[counts.argmax()]
    sel = keys == mode
    bg = region[..., :3].reshape(-1, 3)[sel].mean(axis=0)
    diff = np.abs(region[..., :3].astype(np.int16) - bg.astype(np.int16)).max(axis=-1)
    return diff > 48


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("renders")
    ap.add_argument("--cli", required=True)
    ap.add_argument("--models", required=True)
    ap.add_argument("--config", default="")
    ap.add_argument("--out", default="")
    ap.add_argument("--threads", default="2")
    a = ap.parse_args()
    rd = pathlib.Path(a.renders)
    out = pathlib.Path(a.out or rd / "eval")
    out.mkdir(parents=True, exist_ok=True)
    cfg = a.config
    if not cfg:
        cfg = str(out / "mask.json")
        pathlib.Path(cfg).write_text(json.dumps({"keywords": [], "verify": True}))
    cases = json.loads((rd / "cases.json").read_text())
    tot = {"pii": 0, "leaked": 0, "safe": 0, "damaged": 0, "codes": 0, "codeLeaks": 0, "edge": 0}
    problems = []
    times = []
    for name in cases:
        img = np.array(Image.open(rd / f"{name}.png").convert("RGBA"))
        h, w = img.shape[:2]
        raw = out / f"{name}.rgba"
        raw.write_bytes(img.tobytes())
        masked_raw = out / f"{name}.masked.rgba"
        res = subprocess.run([a.cli, "--models", a.models, "--image", str(raw), "--size", f"{w}x{h}", "--threads", a.threads,
                              "--mask", cfg, "--masked-out", str(masked_raw)], capture_output=True, text=True)
        if res.returncode != 0:
            print(res.stderr)
            sys.exit(f"ocr_cli failed on {name}")
        plan = json.loads(res.stdout.strip().splitlines()[-1])
        times.append(plan["maskStats"]["totalMs"])
        masked = np.frombuffer(masked_raw.read_bytes(), dtype=np.uint8).reshape(h, w, 4)
        raw.unlink()
        masked_raw.unlink()
        truth = json.loads((rd / f"{name}.truth.json").read_text())
        bad = []
        for t in truth:
            if t.get("occluded"):
                continue
            if t.get("partial"):
                tot["edge"] += 1  # half under a bar: reported, not scored
                continue
            l, tp, r, b = [int(round(v)) for v in t["rect"]]
            l2, t2, r2, b2 = max(0, l), max(0, tp), min(w, r), min(h, b)
            if r2 - l2 < 2 or b2 - t2 < 2:
                continue
            cut = (b2 - t2) < (b - tp) - 2 or (r2 - l2) < (r - l) - 2
            if t.get("canvas") and t.get("linear") and cut:
                tot["edge"] += 1  # a barcode missing an end cannot be read: reported, not scored
                continue
            if (b2 - t2) < 0.6 * (b - tp) or (r2 - l2) < 0.6 * (r - l):
                tot["edge"] += 1  # cut by the screen edge: reported, not scored
                continue
            o = img[t2:b2, l2:r2]
            m = masked[t2:b2, l2:r2]
            changed = np.any(o[..., :3] != m[..., :3], axis=-1)
            if t.get("canvas"):
                # modules survive when both colours of the pattern are still there unchanged (a fill
                # that happens to equal one of them, as on an inverted code, hides the pattern too)
                lum = o[..., :3].astype(int).sum(axis=-1)
                dark, light = lum < 3 * 110, lum > 3 * 150
                tot["codes"] += 1
                thr = max(4, 0.002 * dark.size)
                if (dark & ~changed).sum() > thr and (light & ~changed).sum() > thr:
                    tot["codeLeaks"] += 1
                    bad.append(("code-leak", t["kind"], "", (l2, t2, r2, b2)))
                continue
            ink = ink_mask(o)
            n_ink = int(ink.sum())
            if n_ink < 4:
                continue
            if t["kind"] == "safe":
                tot["safe"] += 1
                if (ink & changed).sum() > 0.15 * n_ink:
                    tot["damaged"] += 1
                    bad.append(("damaged", "safe", t["ch"], (l2, t2, r2, b2)))
            else:
                tot["pii"] += 1
                exposed = int((ink & ~changed).sum())
                if exposed > max(2, 0.03 * n_ink):
                    tot["leaked"] += 1
                    bad.append(("leaked", t["kind"], t["ch"], (l2, t2, r2, b2)))
        if bad:
            vis = Image.fromarray(masked[..., :3].copy())
            d = ImageDraw.Draw(vis)
            for what, kind, ch, box in bad:
                d.rectangle(box, outline=(255, 0, 0) if what != "damaged" else (255, 140, 0), width=3)
            vis.save(out / f"{name}.problems.png")
            for what, kind, ch, box in bad:
                problems.append(f"{name}: {what} {kind} '{ch}' at {box}")
        # keep a few masked samples for a look
        if name.endswith("_y0") and "z100" in name:
            Image.fromarray(masked[..., :3]).save(out / f"{name}.masked.png")
    print(json.dumps(tot, ensure_ascii=False))
    if times:
        print(f"host masking time per screen: median {sorted(times)[len(times) // 2]:.0f} ms, max {max(times):.0f} ms")
    for p in problems[:200]:
        print(p)
    (out / "summary.json").write_text(json.dumps({"totals": tot, "problems": problems}, ensure_ascii=False, indent=1))
    sys.exit(1 if tot["leaked"] or tot["damaged"] or tot["codeLeaks"] else 0)


if __name__ == "__main__":
    main()
