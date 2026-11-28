#!/usr/bin/env python3
"""Enriches a GPX with OSM note points with the full text of the notes (offline, for AceCyklo).

For every <wpt> linking to openstreetmap.org/note/N it downloads the note from the OSM API,
uses its exact coordinates, puts the whole comment thread into <desc> together with the tags of the
OSM objects the note refers to. Closed notes and points without a note are skipped. An optional
JSON with tasks {"id": {"name": ..., "cmt": ...}} adds a name and a short task (<cmt>),
which AceCyklo shows as "What to do".

Usage: enrich_gpx.py input.gpx output.gpx [tasks.json]
"""
import json
import re
import sys
import time
import urllib.request
import xml.etree.ElementTree as ET
from xml.sax.saxutils import escape, quoteattr

API = "https://api.openstreetmap.org/api/0.6/"
NS = {"g": "http://www.topografix.com/GPX/1/1"}
UA = {"User-Agent": "acecyklo-enrich-gpx/1.0"}


def get(path):
    req = urllib.request.Request(API + path, headers=UA)
    with urllib.request.urlopen(req, timeout=30) as r:
        data = json.load(r)
    time.sleep(0.5)
    return data


def obj_tags(kind, oid):
    try:
        for e in get(f"{kind}/{oid}.json")["elements"]:
            t = e.get("tags") or {}
            return ", ".join(f"{k}={v}" for k, v in t.items())
    except Exception as ex:  # object deleted etc.
        return f"(unavailable: {ex})"
    return ""


def clean(text):
    lines = [l.strip() for l in text.splitlines()]
    return " / ".join(l for l in lines if l)


def main():
    src, dst = sys.argv[1], sys.argv[2]
    tasks = json.load(open(sys.argv[3], encoding="utf-8")) if len(sys.argv) > 3 else {}
    root = ET.parse(src).getroot()
    out_wpts = []
    local = lambda e: e.tag.rsplit("}", 1)[-1]          # GPX 1.0 / 1.1 / no namespace
    wpts_in = [e for e in root if local(e) == "wpt"]
    for w in wpts_in:
        link = next((c for c in w if local(c) == "link"), None)
        href = link.get("href") if link is not None else ""
        name = next(((c.text or "").strip() for c in w if local(c) == "name"), "")
        m = re.search(r"/note/(\d+)", href or "")
        if not m:
            print(f"skipping (not a note): {name}", file=sys.stderr)
            continue
        nid = m.group(1)
        try:
            note = get(f"notes/{nid}.json")
        except Exception as ex:   # 404 deleted, 410 hidden, network outage - process the rest
            print(f"skipping (note {nid} unavailable: {ex}): {name}", file=sys.stderr)
            continue
        p = note["properties"]
        if p["status"] != "open":
            print(f"skipping (note {nid} is {p['status']}): {name}", file=sys.stderr)
            continue
        lon, lat = note["geometry"]["coordinates"]
        desc = [f"OSM note #{nid}"]
        refs = []
        for c in p["comments"]:
            who = c.get("user", "anonymous")
            desc.append(f"{c['date'][:10]} {who} ({c['action']}): {clean(c['text'])}")
            refs += re.findall(r"(node|way|relation)/(\d+)", c["text"])
        for kind, oid in dict.fromkeys(refs):
            desc.append(f"OSM {kind}/{oid}: {obj_tags(kind, oid)}")
        t = tasks.get(nid, {})
        short = re.sub(r"^note \d+:\s*", "", name)
        out_wpts.append(
            f'<wpt lat="{lat:.7f}" lon="{lon:.7f}">'
            f"<name>{escape(t.get('name', short))}</name>"
            f"<cmt>{escape(t.get('cmt', short))}</cmt>"
            f"<desc>{escape(chr(10).join(desc))}</desc>"
            f"<link href={quoteattr(href)}/><type>osm-note</type></wpt>"
        )
        print(f"ok {nid}: {t.get('name', short)}", file=sys.stderr)

    if wpts_in and not out_wpts:
        # nothing worked (OSM unavailable, no open notes) - do not write an empty result
        sys.exit("no point was processed - output not written")
    text = open(src, encoding="utf-8").read()
    # original points out (self-closing too), the new ones before the first route/track (otherwise before </gpx>)
    text = re.sub(r"<wpt\b[^>]*/>\s*|<wpt\b(?:(?!</wpt>).)*?</wpt>\s*", "", text, flags=re.S)
    m = re.search(r"<(?:rte|trk)\b|</gpx>", text)
    if not m:
        sys.exit(f"{src}: not a GPX (missing </gpx>)")
    text = text[:m.start()] + "\n".join(out_wpts) + "\n" + text[m.start():]
    open(dst, "w", encoding="utf-8").write(text)


if __name__ == "__main__":
    main()
