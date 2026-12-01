#!/usr/bin/env python3
"""droidSDR 命令行客户端。

用法：
    python tools/dsdrctl.py status
    python tools/dsdrctl.py "tune 145.5M"
    python tools/dsdrctl.py "adsb list 10"
    python tools/dsdrctl.py                      # 交互模式

它做三件事：建 adb 端口转发 → 连 127.0.0.1:27183 → 发命令并打印响应。
设备上的服务只监听回环，所以必须先 forward；换设备用 -s <serial>。
"""

import argparse
import socket
import subprocess
import sys

PORT = 27183
TERM = "#END"


def sh(cmd):
    return subprocess.run(cmd, capture_output=True, text=True)


def ensure_forward(serial=None):
    base = ["adb"] + (["-s", serial] if serial else [])
    # adb forward 是幂等的：重复执行只是覆盖同一条规则
    r = sh(base + ["forward", f"tcp:{PORT}", f"tcp:{PORT}"])
    if r.returncode != 0:
        sys.stderr.write((r.stderr or r.stdout).strip() + "\n")
        sys.stderr.write("adb 转发失败：设备连上了吗？（adb devices）\n")
        return False
    return True


def read_block(f):
    """读一个响应块：OK n / ERR ... 直到 #END。返回 (ok, lines)。"""
    first = f.readline()
    if not first:
        return False, ["连接已断开"]
    first = first.rstrip("\n")
    if first.startswith("OK "):
        n = int(first[3:] or 0)
        lines = []
        for _ in range(n):
            line = f.readline()
            if not line:
                break
            lines.append(line.rstrip("\n"))
        # 吃掉 #END
        f.readline()
        return True, lines
    lines = [first]
    while True:
        line = f.readline()
        if not line or line.rstrip("\n") == TERM:
            break
        lines.append(line.rstrip("\n"))
    return False, lines


def run(commands, host, serial):
    if not ensure_forward(serial):
        return 1
    try:
        sock = socket.create_connection((host, PORT), timeout=8)
    except OSError as e:
        sys.stderr.write(f"连不上 {host}:{PORT}：{e}\n应用在运行吗？菜单 → 命令行 是否开着？\n")
        return 1
    f = sock.makefile("rw", encoding="utf-8", newline="\n")
    f.readline()  # 服务端问候语
    rc = 0
    for cmd in commands:
        f.write(cmd + "\n")
        f.flush()
        ok, lines = read_block(f)
        for line in lines:
            print(line)
        if not ok:
            rc = 2
    f.write("quit\n")
    f.flush()
    sock.close()
    return rc


def main():
    ap = argparse.ArgumentParser(description="droidSDR 命令行客户端（经 adb forward）")
    ap.add_argument("command", nargs="*", help="要执行的命令；不给则进入交互模式")
    ap.add_argument("-s", "--serial", help="adb 设备序列号（多设备时用）")
    ap.add_argument("--host", default="127.0.0.1", help="转发后的本地地址，默认 127.0.0.1")
    args = ap.parse_args()

    if args.command:
        return run([" ".join(args.command)], args.host, args.serial)

    if not ensure_forward(args.serial):
        return 1
    try:
        sock = socket.create_connection((args.host, PORT), timeout=8)
    except OSError as e:
        sys.stderr.write(f"连不上 {args.host}:{PORT}：{e}\n")
        return 1
    f = sock.makefile("rw", encoding="utf-8", newline="\n")
    sys.stdout.write(f.readline())
    sys.stdout.write("help 查看命令，quit 退出\n")
    while True:
        try:
            cmd = input("dsdr> ").strip()
        except (EOFError, KeyboardInterrupt):
            break
        if not cmd:
            continue
        if cmd in ("quit", "exit"):
            break
        f.write(cmd + "\n")
        f.flush()
        ok, lines = read_block(f)
        for line in lines:
            print(line)
    sock.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
