# SPDX-License-Identifier: GPL-3.0-or-later

# /// script
# requires-python = ">=3.11"
# dependencies = ["numpy"]
# ///
"""Find, in a new firmware's dyld shared cache, the addresses iDroid uses in an old one.

fwprep's code patches (tools/fwprep/cache.go) and ikernel's tables (kernel/loader.cpp) name
unslid addresses of one build's cache. For each address of the old cache this prints the
address in the new cache that holds the same thing, and how it was found:

  code     the same instructions around it, with the operands that move between builds
           (ADRP pages, ADD/LDR page offsets after an ADRP, B/BL targets) left out; failing
           that, the same calls around it: each BL compared by what it calls (an exported
           function's name, an objc_msgSend stub's selector), anchored on a call near it
  export   an exported symbol of its image, by name
  literal  an 8-byte constant its image holds once (`literal:ADDR`)
  stub     an objc_msgSend stub for the same selector, or a stub that jumps to the same
           exported function, within a branch's reach of NEAR (`stub:ADDR@NEAR`, NEAR an
           address of the new cache)

`--sum N` adds the SHA-256 of N instruction words at each new address, as codePatch.sum
takes it. Nothing of the caches is written or kept.

usage: uv run fw/port_cache.py [--sum N] OLD_CACHE_DIR NEW_CACHE_DIR ITEM...
  ITEM: ADDR (code or export), literal:ADDR, stub:ADDR@NEAR
"""
import bisect
import hashlib
import mmap
import os
import struct
import sys
from pathlib import Path

import numpy as np

LC_SEGMENT_64, LC_EXPORTS_TRIE, LC_DYLD_INFO_ONLY = 0x19, 0x80000033, 0x80000022
BL_REACH = 1 << 27


def adrp_page(pc, w):
    imm = ((w >> 29) & 3) | ((w >> 3) & 0x1FFFFC)
    imm = (imm ^ (1 << 20)) - (1 << 20)
    return ((pc >> 12) + imm) << 12


def branch_target(pc, w):
    return pc + ((((w & 0x3FFFFFF) << 2) ^ 0x8000000) - 0x8000000)


class Cache:
    """A shared cache's files, mappings, images and their exports."""

    def __init__(self, d):
        self.files, self.maps, self.names, main = [], [], [], None
        for p in sorted(Path(d).glob("dyld_shared_cache_arm64e*")):
            if p.suffix in (".map", ".atlas") or ".symbols" in p.name:
                continue
            with open(p, "rb") as f:
                b = mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ)
            if b[:5] != b"dyld_":
                continue
            off, cnt = struct.unpack_from("<II", b, 0x10)
            for k in range(cnt):
                a, s, fo = struct.unpack_from("<QQQ", b, off + k * 32)
                self.maps.append((a, s, fo, len(self.files)))
            self.files.append(b)
            self.names.append(p.name)
            if p.name == "dyld_shared_cache_arm64e":
                main = b
        if main is None:
            sys.exit(f"no dyld_shared_cache_arm64e in {d}")
        self.maps.sort()
        self.starts = [m[0] for m in self.maps]
        self.uuid = main[0x58:0x68].hex()
        off, cnt = struct.unpack_from("<II", main, 0x1C0)
        if cnt == 0:
            off, cnt = struct.unpack_from("<II", main, 0x18)
        self.images = []
        for k in range(cnt):
            a, = struct.unpack_from("<Q", main, off + k * 32)
            po, = struct.unpack_from("<I", main, off + k * 32 + 24)
            self.images.append((a, main[po:main.find(b"\0", po)].decode()))
        self.images.sort()
        self.image_starts = [i[0] for i in self.images]
        self._info, self._exports, self._names, self._sel = {}, {}, {}, {}

    def read(self, a, n):
        i = bisect.bisect_right(self.starts, a) - 1
        if i < 0:
            return None
        ma, s, fo, fi = self.maps[i]
        if a >= ma + s:
            return None
        n = min(n, ma + s - a)
        return self.files[fi][fo + a - ma:fo + a - ma + n]

    def subcache(self, a):
        """The suffix of the file of the cache that holds a (".36"; "" for the main file)."""
        i = bisect.bisect_right(self.starts, a) - 1
        if i < 0 or a >= self.maps[i][0] + self.maps[i][1]:
            return None
        name = self.names[self.maps[i][3]]
        return name[len("dyld_shared_cache_arm64e"):]

    def words(self, a, n):
        b = self.read(a, 4 * n)
        return list(struct.unpack("<%dI" % (len(b) // 4), b)) if b else []

    def cstr(self, a):
        b = self.read(a, 256)
        return b[:b.find(b"\0")].decode(errors="replace") if b and b"\0" in b else None

    def image_of(self, a):
        i = bisect.bisect_right(self.image_starts, a) - 1
        return self.images[i] if i >= 0 else None

    def image(self, path):
        for h, n in self.images:
            if n == path:
                return h
        return None

    def info(self, h):
        if h in self._info:
            return self._info[h]
        ncmds, size = struct.unpack_from("<II", self.read(h, 32), 16)
        cmds, p, segs, secs, trie = self.read(h + 32, size), 0, {}, [], None
        for _ in range(ncmds):
            cmd, cs = struct.unpack_from("<II", cmds, p)
            if cmd == LC_SEGMENT_64:
                name = cmds[p + 8:p + 24].rstrip(b"\0").decode()
                segs[name] = struct.unpack_from("<QQQ", cmds, p + 24)
                for k in range(struct.unpack_from("<I", cmds, p + 64)[0]):
                    q = p + 72 + k * 80
                    secs.append((cmds[q + 16:q + 32].rstrip(b"\0").decode(), cmds[q:q + 16].rstrip(b"\0").decode(),
                                 *struct.unpack_from("<QQ", cmds, q + 32)))
            elif cmd == LC_EXPORTS_TRIE:
                trie = struct.unpack_from("<II", cmds, p + 8)
            elif cmd == LC_DYLD_INFO_ONLY and trie is None:
                trie = struct.unpack_from("<II", cmds, p + 40)
            p += cs
        self._info[h] = {"segs": segs, "secs": secs, "trie": trie}
        return self._info[h]

    def text(self, h):
        vm, size, _ = self.info(h)["segs"]["__TEXT"]
        return vm, size

    def exports(self, h):
        if h in self._exports:
            return self._exports[h]
        info, out = self.info(h), {}
        if info["trie"] and info["trie"][1]:
            lvm, _, lfo = info["segs"]["__LINKEDIT"]
            t = self.read(lvm + info["trie"][0] - lfo, info["trie"][1])

            def uleb(i):
                v = s = 0
                while True:
                    x = t[i]
                    i += 1
                    v |= (x & 0x7F) << s
                    s += 7
                    if not x & 0x80:
                        return v, i

            stack = [(0, "")]
            while stack:
                node, prefix = stack.pop()
                term, i = uleb(node)
                if term:
                    flags, j = uleb(i)
                    if not flags & 8:  # not a re-export
                        out[prefix] = h + uleb(j)[0]
                i += term
                n = t[i]
                i += 1
                for _ in range(n):
                    e = t.index(b"\0", i)
                    edge = t[i:e].decode(errors="replace")
                    child, i = uleb(e + 1)
                    stack.append((child, prefix + edge))
        self._exports[h] = out
        return out

    def export_name(self, a):
        img = self.image_of(a)
        if not img:
            return None
        if img[0] not in self._names:
            self._names[img[0]] = {v: k for k, v in self.exports(img[0]).items()}
        return self._names[img[0]].get(a)

    def symbol(self, a):
        img = self.image_of(a)
        if not img:
            return "?"
        best = max(((v, n) for n, v in self.exports(img[0]).items() if v <= a), default=None)
        base = os.path.basename(img[1])
        return f"{base} {best[1]}+{a - best[0]:#x}" if best else f"{base}+{a - img[0]:#x}"

    def selector_of_stub(self, a):
        """The selector of an objc_msgSend stub (adrp x1; add x1, x1; b objc_msgSend)."""
        if a not in self._sel:
            w = self.words(a, 2)
            self._sel[a] = (self.cstr(adrp_page(a, w[0]) + ((w[1] >> 10) & 0xFFF))
                            if len(w) == 2 and w[0] & 0x9F00001F == 0x90000001 and w[1] & 0xFFC003FF == 0x91000021
                            else None)
        return self._sel[a]

    def stub_target(self, a):
        """Where a stub that jumps by x16 goes (adrp x16; add x16, x16; br x16)."""
        w = self.words(a, 3)
        if len(w) == 3 and w[0] & 0x9F00001F == 0x90000010 and w[1] & 0xFFC003FF == 0x91000210 and w[2] == 0xD61F0200:
            return adrp_page(a, w[0]) + ((w[1] >> 10) & 0xFFF)
        return None

    def callee(self, t):
        """What a branch to t calls, as a build-independent token."""
        sel = self.selector_of_stub(t)
        if sel:
            return ("msg", sel)
        real = self.stub_target(t) or t
        name = self.export_name(real)
        return ("call", name) if name else ("call?",)


# ---- matching code ----

def mask(ws):
    """Per word, the bits that stay between builds: ADRP pages, the page offsets after them and
    branch targets out."""
    out, pages = [], {}
    for i, w in enumerate(ws):
        m = 0xFFFFFFFF
        if w & 0x9F000000 == 0x90000000:
            m, pages[w & 31] = 0x9F00001F, i
        elif w & 0x7C000000 == 0x14000000:
            m = 0xFC000000
        elif (w >> 5) & 31 in pages and i - pages[(w >> 5) & 31] <= 6 and (
                w & 0xFF800000 == 0x91000000 or w & 0x3B000000 == 0x39000000):
            m = ~(0xFFF << 10) & 0xFFFFFFFF
        out.append(m)
    return out


def by_bytes(old, new, a, before, after):
    img = old.image_of(a)
    h = new.image(img[1])
    if h is None:
        return []
    ws = old.words(a - 4 * before, before + after)
    ms = mask(ws)
    run = best = 0
    start = None
    for i, m in enumerate(ms):
        run = run + 1 if m == 0xFFFFFFFF else 0
        if run > best:
            best, start = run, i - run + 1
    if not best:
        return []
    k = min(best, 4)
    anchor = struct.pack("<%dI" % k, *ws[start:start + k])
    tv, ts = new.text(h)
    blob, hits = new.read(tv, ts), []
    i = blob.find(anchor)
    while i >= 0:
        if i % 4 == 0:
            s = tv + i - 4 * start
            cand = new.words(s, before + after)
            if len(cand) == len(ws) and all((c & m) == (w & m) for c, w, m in zip(cand, ws, ms)):
                hits.append(s + 4 * before)
        i = blob.find(anchor, i + 1)
    return hits


def tokens(c, a, n):
    out, pages = [], {}
    for i, w in enumerate(c.words(a, n)):
        pc = a + 4 * i
        if w & 0x7C000000 == 0x14000000:
            out.append(("bl" if w >> 31 else "b",) + c.callee(branch_target(pc, w)))
        elif w & 0x9F000000 == 0x90000000:
            pages[w & 31] = adrp_page(pc, w)
            out.append(("adrp", w & 31))
        elif w & 0xFF800000 == 0x91000000 and (w >> 5) & 31 in pages:
            s = c.cstr(pages[(w >> 5) & 31] + ((w >> 10) & 0xFFF))
            out.append(("add", w & 31, s if s and s.isprintable() and len(s) > 2 else None))
        elif w & 0x3B000000 == 0x39000000 and (w >> 5) & 31 in pages:
            out.append(("ldr", w & 0xFFC0001F))
        elif w & 0x7E000000 in (0x34000000, 0x36000000):
            out.append(("cb", w & 0xFF00001F))
        elif w & 0xFF000010 == 0x54000000:
            out.append(("b.cond", w & 15))
        else:
            out.append(w)
    return out


def bl_sites(c, h, want):
    """The BLs in image h whose callee is want."""
    tv, ts = c.text(h)
    w = np.frombuffer(c.read(tv, ts), dtype="<u4")
    idx = np.nonzero((w & 0xFC000000) == 0x94000000)[0]
    off = (w[idx] & 0x3FFFFFF).astype(np.int64) << 2
    off = np.where(off & 0x8000000, off - 0x10000000, off)
    targets = tv + idx.astype(np.int64) * 4 + off
    return [tv + 4 * int(i) for i, t in zip(idx, targets) if c.callee(int(t)) == want]


def by_calls(old, new, a, before=16, after=16):
    img = old.image_of(a)
    h = new.image(img[1])
    if h is None:
        return None, 0
    ref = tokens(old, a - 4 * before, before + after)
    for i in sorted(range(len(ref)), key=lambda i: abs(i - before)):
        t = ref[i]
        if not (isinstance(t, tuple) and t[0] == "bl" and t[1] in ("msg", "call")):
            continue
        scored = sorted(((sum(p == q for p, q in zip(ref, tokens(new, s - 4 * i, before + after))), s - 4 * i + 4 * before)
                         for s in bl_sites(new, h, t[1:])), reverse=True)
        if scored and (len(scored) == 1 or scored[1][0] < scored[0][0]):
            return scored[0][1], scored[0][0]
    return None, 0


def port_code(old, new, a):
    name = old.export_name(a)
    if name:
        h = new.image(old.image_of(a)[1])
        if h is not None and name in new.exports(h):
            return new.exports(h)[name], f"export {name}"
    for before, after in ((12, 12), (8, 8), (4, 8), (0, 8), (2, 6), (0, 4)):
        hits = by_bytes(old, new, a, before, after)
        if len(hits) == 1:
            return hits[0], f"code, same instructions ({before}+{after} words)"
    found, score = by_calls(old, new, a)
    if found:
        return found, f"code, same calls ({score}/32 words agree)"
    return None, "not found"


def port_literal(old, new, a):
    value = old.read(a, 8)
    img = old.image_of(a)

    def where(c, h):
        tv, ts = c.text(h)
        blob, out = c.read(tv, ts), []
        i = blob.find(value)
        while i >= 0:
            if i % 8 == 0:
                out.append(tv + i)
            i = blob.find(value, i + 1)
        return out

    h = new.image(img[1])
    mine, theirs = where(old, img[0]), (where(new, h) if h is not None else [])
    if mine == [a] and len(theirs) == 1:
        return theirs[0], f"literal {struct.unpack('<d', value)[0]!r}, once in its image"
    return None, f"literal: {len(mine)} in the old image, {len(theirs)} in the new"


def port_stub(old, new, a, near):
    sel = old.selector_of_stub(a)
    target = old.stub_target(a)
    want = ("msg", sel) if sel else ("call", old.export_name(target)) if target else None
    if want is None or want == ("call", None):
        return None, "not a stub"
    best = None
    for k, (h, name) in enumerate(new.images):
        if "libobjcMsgSend" not in name:
            continue
        end = min(new.images[k + 1][0] if k + 1 < len(new.images) else h + BL_REACH, h + BL_REACH)
        if end < near - BL_REACH or h > near + BL_REACH:
            continue
        a0 = max(h, near - BL_REACH)
        while a0 < end:
            b = new.read(a0, min(1 << 20, end - a0))
            if not b:
                a0 += 1 << 20
                continue
            w = np.frombuffer(b[:len(b) // 4 * 4], dtype="<u4")
            for i in np.nonzero(((w & 0x9F00001F) == 0x90000001) | ((w & 0x9F00001F) == 0x90000010))[0]:
                s = a0 + 4 * int(i)
                if abs(s - near) < BL_REACH - 8 and new.callee(s) == want and (best is None or abs(s - near) < abs(best - near)):
                    best = s
            a0 += len(b)
    return (best, f"stub for {want[1]}") if best else (None, f"no stub for {want[1]} in reach")


def main(argv):
    sums = 0
    if len(argv) > 1 and argv[0] == "--sum":
        sums, argv = int(argv[1]), argv[2:]
    if len(argv) < 3:
        sys.exit(__doc__)
    old, new = Cache(argv[0]), Cache(argv[1])
    print(f"old cache {old.uuid}, new cache {new.uuid}")
    for item in argv[2:]:
        kind, _, rest = item.rpartition(":")
        addr, _, near = rest.partition("@")
        a = int(addr, 16)
        if kind == "literal":
            found, how = port_literal(old, new, a)
        elif kind == "stub":
            found, how = port_stub(old, new, a, int(near, 16))
        else:
            found, how = port_code(old, new, a)
        line = f"{a:#x} -> {found:#x}  {how}  [{new.symbol(found)}]" if found else f"{a:#x} -> ?  {how}  [{old.symbol(a)}]"
        if found and sums:
            line += "  sum " + hashlib.sha256(new.read(found, 4 * sums)).hexdigest()
        print(line)


if __name__ == "__main__":
    main(sys.argv[1:])
