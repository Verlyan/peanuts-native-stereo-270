#!/usr/bin/env python3
import io, json, shutil, urllib.parse, urllib.request
from pathlib import Path
from PIL import Image

REPO = Path(__file__).resolve().parent.parent
OUT = Path.home() / "Downloads" / "peanuts-discord-covers"
OUT.mkdir(parents=True, exist_ok=True)

# 1. Copy & upscale Peanuts Native fallback logo to 512x512 peanuts.png
peanuts_dst = OUT / "peanuts.png"
if not peanuts_dst.exists():
    icons = sorted((REPO / "android/app/src/main/res").rglob("ic_launcher*.png"))
    if icons:
        im = Image.open(icons[-1]).convert("RGBA").resize((512, 512), Image.LANCZOS)
        im.save(peanuts_dst, "PNG")
        print(f"Created fallback: {peanuts_dst.name}")

# 2. Load all supported games from peanuts/games.json
data = json.loads((REPO / "peanuts/games.json").read_text())
games = data["games"] if isinstance(data, dict) and "games" in data else data

added, skipped, failed = [], 0, []
for g in games:
    tid = (g.get("id") or g.get("title_id") or "").strip().lower()
    name = (g.get("name") or g.get("title") or "").strip()
    if len(tid) != 16 or not name:
        continue
    dst = OUT / f"{tid}.png"
    if dst.exists():
        skipped += 1
        continue
    clean = name.replace("®", "").replace("™", "").replace("–", "-").split("(")[0].strip()
    q = urllib.parse.quote(clean)
    host = "search.nintendo-europe." + "com"
    api = "https://" + host + "/en/select?q=" + q + "&fq=type:GAME%20AND%20system_type:nintendoswitch*&rows=1&wt=json"
    try:
        req = urllib.request.Request(api, headers={"User-Agent": "Mozilla/5.0"})
        with urllib.request.urlopen(req, timeout=8) as r:
            docs = json.loads(r.read())["response"]["docs"]
        if not docs:
            failed.append((tid, name, "no eShop match"))
            continue
        img_url = docs[0].get("image_url_sq_s") or docs[0].get("image_url") or ""
        if img_url.startswith("//"):
            img_url = "https:" + img_url
        if not img_url:
            failed.append((tid, name, "no image_url"))
            continue
        req2 = urllib.request.Request(img_url, headers={"User-Agent": "Mozilla/5.0"})
        with urllib.request.urlopen(req2, timeout=10) as r2:
            im = Image.open(io.BytesIO(r2.read())).convert("RGBA").resize((512, 512), Image.LANCZOS)
            im.save(dst, "PNG")
        added.append((tid, name))
        print(f"[NEW] {tid}.png  <-  {name}")
    except Exception as e:
        failed.append((tid, name, str(e)))

print(f"\nDone! Folder: {OUT}")
print(f"New downloaded: {len(added)} | Already present: {skipped} | Missing: {len(failed)}")
if failed:
    print("Games without eShop match (will use 'peanuts' fallback):")
    for tid, name, reason in failed[:15]:
        print(f"  {tid} ({name}): {reason}")
