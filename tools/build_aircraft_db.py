#!/usr/bin/env python3
"""生成离线机型库 assets/aircraft.bin。

数据源：https://github.com/wiedehopf/tar1090-db 的 db/*.js（按 ICAO 地址前缀分片，
每个文件是 gzip 的 JSON：{"<hex6>": ["<注册号>", "<机型代码>", "<国家>", "<机型全称>"]}）。

只保留 App 需要的两样东西：ICAO24 → 机型代码 / 机型全称。注册号用不上（界面上
显示呼号更有信息量），省下来的体积不小。

输出格式（小端）：
    magic   "ACD1"
    u32     recordCount
    records recordCount × { 3 字节大端 hex; u16 typeIdx }   按 hex 升序
    u16     nameCount
    names   nameCount × { u8 codeLen; code; u8 nameLen; name(UTF-8) }

分片会缓存到系统临时目录，重复运行只重算不重下。

用法：
    python tools/build_aircraft_db.py
    python tools/build_aircraft_db.py --out X --refresh
"""

import argparse
import gzip
import json
import os
import struct
import sys
import tempfile
import urllib.request
from concurrent.futures import ThreadPoolExecutor

API = "https://api.github.com/repos/wiedehopf/tar1090-db/contents/db"
RAW = "https://raw.githubusercontent.com/wiedehopf/tar1090-db/master/db/{}"
UA = {"User-Agent": "droidsdr-build/1.0"}
CACHE = os.path.join(tempfile.gettempdir(), "droidsdr-aircraft-db")

SKIP_TYPES = {"", "00", "0000", "----", "N/A", "NA"}


def fetch(url, timeout=90):
    req = urllib.request.Request(url, headers=UA)
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return r.read()


def shard_file(name):
    return os.path.join(CACHE, name)


def download(name, refresh=False):
    path = shard_file(name)
    if os.path.exists(path) and not refresh and os.path.getsize(path) > 0:
        return name, True
    try:
        data = fetch(RAW.format(name))
        with open(path, "wb") as f:
            f.write(data)
        return name, True
    except Exception as e:
        print(f"  跳过 {name}: {e}", flush=True)
        return name, False


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=os.path.join("app", "src", "main", "assets", "aircraft.bin"))
    ap.add_argument("--refresh", action="store_true", help="忽略缓存重新下载")
    args = ap.parse_args()

    os.makedirs(CACHE, exist_ok=True)
    listing = json.loads(fetch(API).decode("utf-8"))
    # files.js 是清单本身（JSON 数组），不是数据分片
    shards = sorted(
        f["name"] for f in listing
        if f["name"].endswith(".js") and f["name"] != "files.js"
    )
    print(f"分片 {len(shards)} 个（缓存目录 {CACHE}）", flush=True)

    with ThreadPoolExecutor(max_workers=8) as pool:
        results = list(pool.map(lambda n: download(n, args.refresh), shards))
    ok = [n for n, good in results if good]
    print(f"可用分片 {len(ok)}/{len(shards)}", flush=True)

    db = {}
    for i, name in enumerate(ok, 1):
        try:
            with gzip.open(shard_file(name), "rb") as f:
                table = json.loads(f.read().decode("utf-8", "replace"))
            if not isinstance(table, dict):
                continue
        except Exception as e:
            print(f"  {name}: 解析失败（{e}）", flush=True)
            continue
        # 分片里的键是"去掉文件名前缀后的剩余位"：7.js 的 "80001" 表示 0x780001
        prefix = name[:-3]
        for key, v in table.items():
            hex6 = prefix + key
            if len(hex6) != 6:
                continue
            try:
                code = (v[1] or "").strip().upper()
                full = (v[3] or "").strip()
            except (IndexError, AttributeError):
                continue
            if not code or code in SKIP_TYPES:
                continue
            db[int(hex6, 16)] = (code, full)
        if i % 10 == 0 or i == len(ok):
            print(f"  [{i}/{len(ok)}] 累计 {len(db)} 条", flush=True)

    codes = sorted({c for c, _ in db.values()})
    idx = {c: i for i, c in enumerate(codes)}
    names = [""] * len(codes)
    # 同一机型代码可能对应多种全称写法，取最短的一条（通常是 "BOEING 737-800" 这类干净写法）
    for code, full in db.values():
        i = idx[code]
        if full and (not names[i] or len(full) < len(names[i])):
            names[i] = full

    print(f"记录 {len(db)} 条，机型 {len(codes)} 种", flush=True)

    records = sorted(db.items())
    buf = bytearray()
    buf += b"ACD1"
    buf += struct.pack("<I", len(records))
    for h, (code, _) in records:
        # 3 字节大端 hex + u16 机型索引：Kotlin 侧按 5 字节一条解析
        buf += bytes(((h >> 16) & 0xFF, (h >> 8) & 0xFF, h & 0xFF))
        buf += struct.pack("<H", idx[code])
    buf += struct.pack("<H", len(codes))
    for code in codes:
        cb = code.encode("ascii", "replace")[:15]
        nb = names[idx[code]].encode("utf-8", "replace")[:95]
        buf += bytes([len(cb)]) + cb + bytes([len(nb)]) + nb

    out = args.out
    os.makedirs(os.path.dirname(out) or ".", exist_ok=True)
    with open(out, "wb") as f:
        f.write(buf)
    print(f"已写入 {out}：{len(buf) / 1e6:.2f} MB", flush=True)


if __name__ == "__main__":
    sys.exit(main())
