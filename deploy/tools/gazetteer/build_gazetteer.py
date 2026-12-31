#!/usr/bin/env python3
"""离线地名库构建（doc/航迹参与交叉印证设计.md 3.1、10.1）。

输入目录里放 GeoNames 各国文件（XX.zip、no-country.zip，https://download.geonames.org/export/dump/）
和 OurAirports 的 airports.csv（https://ourairports.com/data/）。下载内容按不可信数据处理：
只解析制表符/CSV 字段，不执行任何内容。请用 python3 -I 运行。

另需 cities15000.zip 和 countryInfo.txt（同一下载目录）：生成同名核对表，区域外人口 ≥ 10 万的城市和全部国家名，
用于判断区域内的同名地点能否自动采用（Kabul、Lima 这类名字在关注区域内只命中同名小村）。

用法：python3 -I build_gazetteer.py <下载目录> <输出 tsv.gz> <同名核对表输出 tsv.gz>

输出列（制表符分隔，UTF-8，gzip）：
id  name  alt_names(|分隔)  feature(类.代码)  country  lat  lng  population  codes(|分隔, ICAO:XXXX / IATA:XXX)  precision_km

GeoNames 数据按 CC BY 4.0 使用，需要署名；OurAirports 数据为公有领域。
"""
import csv
import gzip
import io
import sys
import unicodedata
import zipfile
from pathlib import Path

REGIONS = [  # (名称, 南, 北, 西, 东)
    ("gulf", 12, 33, 43, 63),
    ("red_sea", 11, 30, 32, 44),
    ("russia_ukraine", 43, 57, 22, 42),
    ("egypt", 20, 34, 24, 37),
]
S_CODES = {"PRT", "AIRP", "AIRB", "AIRF", "AIRH", "MILB", "INSM", "NVB"}
H_CODES = {"STRT", "GULF", "BAY", "SEA", "CNL"}
PPL_EXCLUDE = {"PPLH", "PPLQ", "PPLW", "PPLX", "PPLCH"}
MIN_POPULATION = 1000
MAX_ALT = 40
AIRPORT_TYPES = {"large_airport", "medium_airport", "small_airport", "heliport", "seaplane_base"}


def in_regions(lat, lng):
    return any(s <= lat <= n and w <= lng <= e for _, s, n, w, e in REGIONS)


def wanted(cls, code, population):
    if cls == "P":
        return code.startswith("PPL") and code not in PPL_EXCLUDE and population >= MIN_POPULATION
    if cls == "S":
        return code in S_CODES
    if cls == "H":
        return code in H_CODES
    if cls == "T":
        return code.startswith("ISL")
    if cls == "A":
        return code == "ADM1"
    return False


def precision(cls, code, population):
    if cls == "P":
        return 10.0 if population >= 100000 else 5.0
    if cls == "A":
        return 50.0
    if cls == "H":
        return {"SEA": 100.0, "GULF": 100.0, "BAY": 20.0, "STRT": 20.0, "CNL": 10.0}.get(code, 20.0)
    if cls == "T":
        return 5.0
    return 2.0


def clean(s, limit=120):
    s = unicodedata.normalize("NFC", s or "").replace("\t", " ").replace("|", " ").strip()
    s = "".join(ch for ch in s if unicodedata.category(ch)[0] != "C")
    return s[:limit]


def key(s):
    return "".join(ch for ch in unicodedata.normalize("NFKC", s).casefold() if ch.isalnum())


def alt_list(name, raw):
    seen = {key(name)}
    out = []
    for a in (raw or "").split(","):
        a = clean(a, 80)
        k = key(a)
        if len(a) < 2 or not k or k in seen:
            continue
        seen.add(k)
        out.append(a)
        if len(out) >= MAX_ALT:
            break
    return out


def km(a, b, c, d):
    from math import asin, cos, radians, sin, sqrt
    p1, p2 = radians(a), radians(c)
    h = sin((p2 - p1) / 2) ** 2 + cos(p1) * cos(p2) * sin(radians(d - b) / 2) ** 2
    return 2 * 6371.0 * asin(sqrt(h))


def geonames(directory):
    rows = {}
    for z in sorted(Path(directory).glob("*.zip")):
        if z.name == "cities15000.zip":
            continue
        with zipfile.ZipFile(z) as zf:
            inner = [n for n in zf.namelist() if n.endswith(".txt") and not n.startswith("readme")]
            for n in inner:
                with zf.open(n) as f:
                    for line in io.TextIOWrapper(f, encoding="utf-8", errors="replace"):
                        c = line.rstrip("\n").split("\t")
                        if len(c) < 19:
                            continue
                        try:
                            gid, lat, lng = int(c[0]), float(c[4]), float(c[5])
                            pop = int(c[14] or 0)
                        except ValueError:
                            continue
                        cls, code = c[6], c[7]
                        if gid in rows or not in_regions(lat, lng) or not wanted(cls, code, pop):
                            continue
                        name = clean(c[1])
                        if not name:
                            continue
                        alts = alt_list(name, c[3])
                        if c[2] and key(c[2]) != key(name) and clean(c[2]) not in alts:
                            alts.insert(0, clean(c[2]))
                        rows[gid] = {"id": "g%d" % gid, "name": name, "alt": alts[:MAX_ALT], "feature": cls + "." + code,
                                     "cc": clean(c[8], 2), "lat": lat, "lng": lng, "pop": pop, "codes": [],
                                     "prec": precision(cls, code, pop)}
    return list(rows.values())


def airports(path, rows):
    airports_g = [r for r in rows if r["feature"] in ("S.AIRP", "S.AIRB", "S.AIRF", "S.AIRH")]
    added = merged = 0
    with open(path, encoding="utf-8", errors="replace", newline="") as f:
        for r in csv.DictReader(f):
            if r.get("type") not in AIRPORT_TYPES:
                continue
            icao = (r.get("icao_code") or "").strip().upper()
            if not icao:
                g = (r.get("gps_code") or "").strip().upper()
                icao = g if len(g) == 4 and g.isalpha() else ""
            if not (len(icao) == 4 and icao.isalnum()):
                continue
            try:
                lat, lng = float(r["latitude_deg"]), float(r["longitude_deg"])
            except (KeyError, ValueError):
                continue
            if not in_regions(lat, lng):
                continue
            codes = ["ICAO:" + icao]
            iata = (r.get("iata_code") or "").strip().upper()
            if len(iata) == 3 and iata.isalpha():
                codes.append("IATA:" + iata)
            near = min(airports_g, key=lambda g: km(lat, lng, g["lat"], g["lng"]), default=None)
            if near is not None and km(lat, lng, near["lat"], near["lng"]) <= 5 and not near["codes"]:
                near["codes"] = codes
                name = clean(r.get("name"))
                if name and key(name) != key(near["name"]) and name not in near["alt"]:
                    near["alt"] = ([name] + near["alt"])[:MAX_ALT]
                merged += 1
                continue
            name = clean(r.get("name"))
            if not name:
                continue
            alts = alt_list(name, r.get("keywords"))
            rows.append({"id": "a%s" % clean(r.get("id"), 12), "name": name, "alt": alts,
                         "feature": "S.AIRH" if r["type"] == "heliport" else "S.AIRP", "cc": clean(r.get("iso_country"), 2),
                         "lat": lat, "lng": lng, "pop": 0, "codes": codes, "prec": 2.0})
            added += 1
    return added, merged


GLOBAL_MIN_POPULATION = 100000


def global_names(directory, out):
    """区域外的大城市（主名称、ASCII 名称）和全部国家名：名称 \t 人口 \t city|country。"""
    rows = []
    with zipfile.ZipFile(Path(directory) / "cities15000.zip") as zf:
        with zf.open("cities15000.txt") as f:
            for line in io.TextIOWrapper(f, encoding="utf-8", errors="replace"):
                c = line.rstrip("\n").split("\t")
                if len(c) < 19:
                    continue
                try:
                    lat, lng, pop = float(c[4]), float(c[5]), int(c[14] or 0)
                except ValueError:
                    continue
                if pop < GLOBAL_MIN_POPULATION or in_regions(lat, lng):
                    continue
                for n in {clean(c[1]), clean(c[2])}:
                    if n:
                        rows.append((n, pop, "city"))
    with open(Path(directory) / "countryInfo.txt", encoding="utf-8", errors="replace") as f:
        for line in f:
            if line.startswith("#"):
                continue
            c = line.rstrip("\n").split("\t")
            if len(c) < 8 or not c[4]:
                continue
            try:
                pop = int(c[7] or 0)
            except ValueError:
                pop = 0
            rows.append((clean(c[4]), pop, "country"))
    with gzip.open(out, "wt", encoding="utf-8", compresslevel=9) as f:
        for n, pop, kind in sorted(set(rows)):
            f.write("%s\t%d\t%s\n" % (n, pop, kind))
    return len(rows)


def main():
    src, out = Path(sys.argv[1]), Path(sys.argv[2])
    if len(sys.argv) > 3:
        print("global names %d" % global_names(src, Path(sys.argv[3])))
    rows = geonames(src)
    n_geo = len(rows)
    added, merged = airports(src / "airports.csv", rows)
    rows.sort(key=lambda r: r["id"])
    with gzip.open(out, "wt", encoding="utf-8", compresslevel=9) as f:
        for r in rows:
            f.write("\t".join([r["id"], r["name"], "|".join(r["alt"]), r["feature"], r["cc"], "%.5f" % r["lat"], "%.5f" % r["lng"],
                               str(r["pop"]), "|".join(r["codes"]), "%g" % r["prec"]]) + "\n")
    by = {}
    for r in rows:
        by[r["feature"].split(".")[0]] = by.get(r["feature"].split(".")[0], 0) + 1
    print("geonames %d, airports added %d merged %d, total %d, by class %s" % (n_geo, added, merged, len(rows), by))


if __name__ == "__main__":
    main()
