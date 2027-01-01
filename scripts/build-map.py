#!/usr/bin/env python3
"""Builds app/src/main/assets/world.bin (the offline world map) from Natural Earth borders.

The source data is pinned to a Natural Earth release and checked against a known SHA-256,
so the asset is reproducible and a tampered download is rejected.
"""
import argparse
import hashlib
import json
import os
import struct
import sys
import urllib.request

# Natural Earth release the map is built from. To move to a newer release, change the tag,
# run with --print-sha256 and paste the new values below.
NE_TAG = "v5.1.2"
URL = ("https://raw.githubusercontent.com/nvkelso/natural-earth-vector/" + NE_TAG + "/"
       "geojson/ne_{scale}m_admin_0_countries.geojson")
SHA256 = {
    "10": "239eec57ac17f100a11e2536cffc56752c318b50ae765b0918ff7aab4ce8f255",
    "50": "3e458fc036ad0a66411f2c1e6cac49c5d7bfb81cb1123bc513b22511a2b7fdeb",
    "110": "6866c877d39cba9c357620878839b336d569f8c662d3cfab4cb1dbe2d39c977f",
}
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app", "src", "main", "assets", "world.bin")
Q = 100
MIN_SPAN = 4

def iso2(props):

    for key in ("ISO_A2", "ISO_A2_EH", "WB_A2", "iso_a2", "iso_a2_eh"):
        v = props.get(key)
        if isinstance(v, str) and len(v) == 2 and v.isalpha():
            return v.upper()
    return "--"

def polygons(geom):
    if geom["type"] == "Polygon":
        return [geom["coordinates"]]
    if geom["type"] == "MultiPolygon":
        return geom["coordinates"]
    return []

def quantize(ring):
    pts, last = [], None
    for lon, lat, *_ in ring:
        p = (max(-18000, min(18000, round(lon * Q))), max(-9000, min(9000, round(lat * Q))))
        if p != last:
            pts.append(p)
            last = p
    if len(pts) > 1 and pts[0] == pts[-1]:
        pts.pop()
    return pts

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--src", help="local GeoJSON instead of downloading")
    ap.add_argument("--scale", default="50", choices=["10", "50", "110"])
    ap.add_argument("--out", default=OUT)
    ap.add_argument("--min-countries", type=int, default=100, help="sanity check")
    ap.add_argument("--print-sha256", action="store_true",
                    help="download, print the SHA-256 of the source data and exit (for updating NE_TAG)")
    a = ap.parse_args()

    if a.src:
        with open(a.src, encoding="utf-8") as f:
            data = json.load(f)
    else:
        url = URL.format(scale=a.scale)
        print("Downloading", url)
        with urllib.request.urlopen(url, timeout=60) as r:
            raw = r.read()
        digest = hashlib.sha256(raw).hexdigest()
        if a.print_sha256:
            print(digest)
            return
        if digest != SHA256[a.scale]:
            sys.exit("ERROR: checksum mismatch for %s\n  expected %s\n  got      %s\n"
                     "Refusing to build the map from unexpected data." % (url, SHA256[a.scale], digest))
        data = json.loads(raw.decode("utf-8"))

    countries = []
    for f in data["features"]:
        props = f.get("properties", {})
        code = iso2(props)
        if code == "AQ" or props.get("ADM0_A3") == "ATA":
            continue
        rings = []
        for poly in polygons(f["geometry"]):
            for ring in poly:
                pts = quantize(ring)
                if len(pts) < 3:
                    continue
                xs = [p[0] for p in pts]
                ys = [p[1] for p in pts]
                if max(xs) - min(xs) < MIN_SPAN and max(ys) - min(ys) < MIN_SPAN:
                    continue
                rings.append(pts)
        if rings:
            countries.append((code, rings))

    os.makedirs(os.path.dirname(os.path.abspath(a.out)), exist_ok=True)
    with open(a.out, "wb") as o:
        o.write(struct.pack(">IH", 0x574D5031, len(countries)))
        for code, rings in countries:
            o.write(code.encode("ascii"))
            o.write(struct.pack(">H", len(rings)))
            for pts in rings:
                o.write(struct.pack(">i", len(pts)))
                o.write(b"".join(struct.pack(">hh", x, y) for x, y in pts))

    n_pts = sum(len(r) for _, rs in countries for r in rs)
    print("%d countries, %d points -> %s (%d KB)" % (len(countries), n_pts, a.out, os.path.getsize(a.out) // 1024))
    if len(countries) < a.min_countries:
        sys.exit("ERROR: suspiciously few countries - is this the admin_0_countries file?")

if __name__ == "__main__":
    main()
