#!/usr/bin/env python3
"""生成离线航司库 assets/airlines.bin。

数据源：https://github.com/wiedehopf/tar1090-db 的 db/operators.js
（gzip 的 JSON：{"<ICAO 三字呼号>": {"n": 名称, "c": 国家, "r": 无线电呼号}}）。

这张表就是 ICAO Doc 8585 的三字航司/机构代码表，dump1090、tar1090、readsb
用的都是它 —— 数据来自各国向 ICAO 报备的官方代码，不是从航班号反推出来的。
App 里用 ADS-B 呼号的前三位去查（CCA1234 → CCA → Air China）。

输出格式（小端）：
    magic   "ALD1"
    u32     recordCount
    records recordCount × {
        u8  codeLen; code(ASCII)          3 位三字码，按字典序升序
        u8  nameLen; name(UTF-8)
        u8  countryLen; country(UTF-8)
        u8  radioLen; radio(UTF-8)
    }

用法：
    python tools/build_airline_db.py
    python tools/build_airline_db.py --refresh
"""

import argparse
import gzip
import json
import os
import struct
import sys
import tempfile
import urllib.request

RAW = "https://raw.githubusercontent.com/wiedehopf/tar1090-db/master/db/operators.js"
UA = {"User-Agent": "droidsdr-build/1.0"}
CACHE = os.path.join(tempfile.gettempdir(), "droidsdr-airline-db")


def fetch(url, timeout=90):
    req = urllib.request.Request(url, headers=UA)
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return r.read()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=os.path.join("app", "src", "main", "assets", "airlines.bin"))
    ap.add_argument("--refresh", action="store_true", help="忽略缓存重新下载")
    args = ap.parse_args()

    os.makedirs(CACHE, exist_ok=True)
    path = os.path.join(CACHE, "operators.js")
    if args.refresh or not os.path.exists(path) or os.path.getsize(path) == 0:
        print("下载 operators.js …", flush=True)
        data = fetch(RAW)
        with open(path, "wb") as f:
            f.write(data)
    with open(path, "rb") as f:
        raw = f.read()
    try:
        text = gzip.decompress(raw)
    except Exception:
        text = raw
    table = json.loads(text.decode("utf-8", "replace"))
    if not isinstance(table, dict):
        print("operators.js 不是字典，放弃", flush=True)
        return 1

    rows = []
    for code, v in table.items():
        code = code.strip().upper()
        if len(code) != 3 or not code.isalpha():
            continue
        try:
            name = (v.get("n") or "").strip()
            country = (v.get("c") or "").strip()
            radio = (v.get("r") or "").strip()
        except AttributeError:
            continue
        if not name:
            continue
        # 占位内容没有信息量：Doc 8585 里 "Unknown or unassigned country" 这类
        # 只说明"这个代码没被分配"，界面应该显示"未收录"而不是一个假名字
        if country.lower().startswith("unknown"):
            country = ""
        rows.append((code, name, country, radio))

    rows.sort(key=lambda r: r[0])
    # 同一个三字码出现两次时保留第一条（排序后相邻，去重保持稳定）
    dedup = []
    for r in rows:
        if dedup and dedup[-1][0] == r[0]:
            continue
        dedup.append(r)
    rows = dedup

    buf = bytearray()
    buf += b"ALD1"
    buf += struct.pack("<I", len(rows))
    for code, name, country, radio in rows:
        for s in (code.encode("ascii", "replace"),
                  name.encode("utf-8", "replace"),
                  country.encode("utf-8", "replace"),
                  radio.encode("utf-8", "replace")):
            buf += bytes([min(len(s), 255)]) + s[:255]

    out = args.out
    os.makedirs(os.path.dirname(out) or ".", exist_ok=True)
    with open(out, "wb") as f:
        f.write(buf)
    print(f"航司 {len(rows)} 条，已写入 {out}：{len(buf) / 1e3:.0f} KB", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
