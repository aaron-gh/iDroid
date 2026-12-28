# SPDX-License-Identifier: GPL-3.0-or-later

# /// script
# requires-python = ">=3.11"
# dependencies = ["numpy"]
# ///
"""Port fwprep's code patches from one build's dyld shared cache to another's.

Takes the patches of one cache as JSON (address, words, expect, sum and flags, as
tools/fwprep/cache.go has them; `DUMP_PATCHES=FILE go test -run DumpPatches` in tools/fwprep
writes them) and, for each, finds where the same code is in the new cache (fw/port_cache.py),
checks that the instructions there are the old ones with only their build-dependent operands
moved, and makes the words again at the new address:

  B, BL     the target ported: a stub or an exported function by what it calls, other code
            by its place in the same function, or by its own instructions
  CBZ, TBZ, B.cond
            the target as for B
  ADRP with the ADD or LDR after it that uses its register
            the address they make ported by where the old code around the patch makes the same
            address: the new code there makes the new one
  others    unchanged

Every patch is reported with what was found and how, and those whose code or operands could
not be ported surely are marked CHECK. The output is Go for tools/fwprep/cache.go. Nothing of
the caches is written or kept.

usage: uv run fw/port_patches.py OLD_CACHE_DIR NEW_CACHE_DIR PATCHES.json KEY [ADDR...]
  ADDR: only the patches at these old addresses
"""
import hashlib
import json
import struct
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from port_cache import BL_REACH, Cache, adrp_page, branch_target, port_code, port_stub, tokens  # noqa: E402

WINDOW = 24  # words of the old code around a patch searched for the addresses its words make


def is_b(w):
    return w & 0x7C000000 == 0x14000000


def is_adrp(w):
    return w & 0x9F000000 == 0x90000000


def is_cb(w):
    return w & 0x7E000000 == 0x34000000


def is_tb(w):
    return w & 0x7E000000 == 0x36000000


def is_bcond(w):
    return w & 0xFF000010 == 0x54000000


def cond_target(pc, w):
    if is_cb(w) or is_bcond(w):
        imm = (w >> 5) & 0x7FFFF
        return pc + (((imm ^ 0x40000) - 0x40000) << 2)
    imm = (w >> 5) & 0x3FFF  # tbz
    return pc + (((imm ^ 0x2000) - 0x2000) << 2)


def enc_b(pc, w, t):
    return (w & 0xFC000000) | (((t - pc) >> 2) & 0x3FFFFFF)


def enc_cond(pc, w, t):
    d = (t - pc) >> 2
    if is_tb(w):
        return (w & ~(0x3FFF << 5) & 0xFFFFFFFF) | ((d & 0x3FFF) << 5)
    return (w & ~(0x7FFFF << 5) & 0xFFFFFFFF) | ((d & 0x7FFFF) << 5)


def enc_adrp(pc, w, page):
    d = ((page >> 12) - (pc >> 12)) & 0x1FFFFF
    return (w & 0x9F00001F) | ((d & 3) << 29) | ((d >> 2) << 5)


def lo12(w):
    """The page offset an ADD or a load/store with an unsigned offset adds, in bytes."""
    imm = (w >> 10) & 0xFFF
    if w & 0xFF800000 == 0x91000000:  # add (immediate)
        return imm
    size = w >> 30
    if w & 0x04800000 == 0x04800000:  # 128-bit SIMD&FP load/store
        size = 4
    return imm << size


def set_lo12(w, off):
    if w & 0xFF800000 == 0x91000000:
        return (w & ~(0xFFF << 10) & 0xFFFFFFFF) | ((off & 0xFFF) << 10)
    size = 4 if w & 0x04800000 == 0x04800000 else w >> 30
    return (w & ~(0xFFF << 10) & 0xFFFFFFFF) | (((off >> size) & 0xFFF) << 10)


def uses_page(w, reg):
    return (w >> 5) & 31 == reg and (w & 0xFF800000 == 0x91000000 or w & 0x3B000000 == 0x39000000)


def addresses_made(c, a, n):
    """The addresses ADRP pairs make in the n words at a: {index of the pair's second word: address}."""
    out, pages = {}, {}
    ws = c.words(a, n)
    for i, w in enumerate(ws):
        if is_adrp(w):
            pages[w & 31] = adrp_page(a + 4 * i, w)
        elif (w >> 5) & 31 in pages and uses_page(w, (w >> 5) & 31):
            out[i] = pages[(w >> 5) & 31] + lo12(w)
    return out


def pointee_value(v):
    """Where a pointer stored in the cache's data points (its low 36 bits, from the cache base)."""
    return 0x180000000 + (v & 0xFFFFFFFFF) if v else 0


def pointee(c, d):
    return pointee_value(struct.unpack("<Q", c.read(d, 8))[0])


_segments = {}


def owner(c, d):
    """(header, path, segment name) of the image whose segment holds d, or None. The images of a
    shared cache have their segments apart, so the image before d is not always its own."""
    if id(c) not in _segments:
        segs = []
        for h, path in c.images:
            try:
                for name, (vm, size, _) in c.info(h)["segs"].items():
                    if size and name != "__LINKEDIT":
                        segs.append((vm, vm + size, h, path, name))
            except (struct.error, TypeError):
                continue
        segs.sort()
        _segments[id(c)] = (segs, [x[0] for x in segs])
    segs, starts = _segments[id(c)]
    import bisect
    i = bisect.bisect_right(starts, d) - 1
    if i >= 0 and segs[i][0] <= d < segs[i][1]:
        return segs[i][2], segs[i][3], segs[i][4]
    return None


def exported_at(c, h, d):
    for name, v in c.exports(h).items():
        if v == d:
            return name
    return None


_selectors = {}


def canonical_selector(c, s):
    """The selector string objc_msgSend's stubs of cache c give for s (the uniqued one)."""
    if id(c) not in _selectors:
        import numpy as np
        table = {}
        # The stubs follow each libobjcMsgSend image, outside its segments (as port_stub finds them).
        for k, (h, path) in enumerate(c.images):
            if "libobjcMsgSend" not in path:
                continue
            end = min(c.images[k + 1][0] if k + 1 < len(c.images) else h + BL_REACH, h + BL_REACH)
            a0 = h
            while a0 < end:
                b = c.read(a0, min(1 << 20, end - a0))
                if not b:
                    a0 += 1 << 20
                    continue
                w = np.frombuffer(b[:len(b) // 4 * 4], dtype="<u4")
                for i in np.nonzero((w & 0x9F00001F) == 0x90000001)[0]:
                    a = a0 + 4 * int(i)
                    sel = c.selector_of_stub(a)
                    if sel and sel not in table:
                        nw = c.words(a, 2)
                        table[sel] = adrp_page(a, nw[0]) + ((nw[1] >> 10) & 0xFFF)
                a0 += len(b)
        _selectors[id(c)] = table
    return _selectors[id(c)].get(s)


class Porter:
    def __init__(self, old, new):
        self.old, self.new = old, new
        self.delta = None  # new - old address of the patch being ported

    def target(self, t, near):
        """A branch target t of the old cache in the new one, or (None, why)."""
        old, new = self.old, self.new
        callee = old.callee(t)
        if callee[0] == "msg" or (callee[0] == "call" and old.stub_target(t)):
            return port_stub(old, new, t, near)
        name = old.export_name(t)
        if name:
            h = new.image(old.image_of(t)[1])
            if h is not None and name in new.exports(h) and abs(new.exports(h)[name] - near) < BL_REACH - 8:
                return new.exports(h)[name], f"export {name}"
            # Out of a branch's reach: a copy of the function another image exports under the
            # same name (objc_msgSend's are in each libobjcMsgSend image).
            for k, (h2, path) in enumerate(new.images):
                if abs(h2 - near) > 2 * BL_REACH:
                    continue
                v = new.exports(h2).get(name)
                if v is not None and abs(v - near) < BL_REACH - 8:
                    return v, f"export {name} of {Path(path).name}, within reach"
        moved = t + self.delta
        if tokens(old, t - 16, 12) == tokens(new, moved - 16, 12):
            return moved, "same place in the moved code"
        found, how = port_code(old, new, t)
        return found, how

    def data(self, d, a, na):
        """An address d that old code made near a (the patch site), in the new cache near na."""
        old, new = self.old, self.new
        lo, nlo = a - 4 * WINDOW, na - 4 * WINDOW
        made, nmade = addresses_made(old, lo, 2 * WINDOW), addresses_made(new, nlo, 2 * WINDOW)
        for i, v in made.items():
            if v == d and i in nmade:
                return nmade[i], "made the same way by the code around it"
        own = owner(old, d)
        if own:
            h, path, seg = own
            name = old.export_name(d) if seg == "__TEXT" else exported_at(old, h, d)
            nh = new.image(path)
            if name and nh is not None and name in new.exports(nh):
                return new.exports(nh)[name], f"export {name}"
            if seg == "__TEXT" and not old.cstr(d):
                nt, why = self.target(d, na)  # code: a function called through a register
                if nt is not None:
                    return nt, why
        s = old.cstr(d)
        if s and len(s) > 2 and s.isprintable():
            sel = canonical_selector(new, s) if own is None or own[1] != old.image_of(a)[1] else None
            if sel:
                return sel, f"the selector {s!r}"
            if own:
                nh = new.image(own[1])
                for sec in (new.info(nh)["secs"] if nh is not None else []):
                    if sec[1] in ("__cstring", "__objc_methname", "__objc_classname"):
                        blob = new.read(sec[2], sec[3])
                        k = blob.find(s.encode() + b"\0")
                        if k >= 0 and (k == 0 or blob[k - 1] == 0):
                            return sec[2] + k, f"the string {s!r} of {Path(own[1]).name}"
        if own and own[2] != "__TEXT":
            found, why = self.slot(d, own)
            if found is not None:
                return found, why
        if own:
            found, why = self.by_functions(d, own)
            if found is not None:
                return found, why
        users = [old.image_of(a)[0]] + ([own[0]] if own and own[0] != old.image_of(a)[0] else [])
        for h in users:
            found, why = self.referenced(d, h)
            if found is not None:
                return found, why
        return None, f"CHECK: address made nowhere near [{own[1] if own else '?'} {own[2] if own else ''}]"

    def by_functions(self, d, own, n=400):
        """d by an exported function of its image that makes it: the same function of the new
        image makes the new address at the same place."""
        old, new = self.old, self.new
        nh = new.image(own[1])
        if nh is None:
            return None, "no such image"
        tv, ts = old.text(own[0])
        nex = new.exports(nh)
        for name, f in sorted(old.exports(own[0]).items(), key=lambda e: e[1]):
            if not tv <= f < tv + ts or name not in nex:
                continue
            made = addresses_made(old, f, n)
            hits = [i for i, v in made.items() if v == d]
            if hits:
                got = addresses_made(new, nex[name], n).get(hits[0])
                if got is not None and tokens(old, f, hits[0] + 1)[-2:] == tokens(new, nex[name], hits[0] + 1)[-2:]:
                    return got, f"made the same way by {name}"
        return None, "no exported function makes it"

    def slot(self, d, own):
        """A pointer slot d (a class reference, a class list entry) in the new image's section of
        the same name that points to the same exported symbol."""
        old, new = self.old, self.new
        t = pointee(old, d)
        town = owner(old, t)
        if town is None:
            return None, "the slot points nowhere known"
        name = exported_at(old, town[0], t)
        nh, nth = new.image(own[1]), new.image(town[1])
        if not name or nh is None or nth is None or name not in new.exports(nth):
            return None, f"the slot points to {t:#x}, not exported"
        nt = new.exports(nth)[name]
        sec = next((s for s in old.info(own[0])["secs"] if s[2] <= d < s[2] + s[3]), None)
        for s in new.info(nh)["secs"]:
            if sec and s[:2] == sec[:2]:
                blob = new.read(s[2], s[3])
                for k in range(0, len(blob) - 7, 8):
                    if pointee_value(struct.unpack_from("<Q", blob, k)[0]) == nt:
                        return s[2] + k, f"the {sec[1]} slot for {name}"
        return None, f"no {sec[1] if sec else '?'} slot for {name}"

    def referenced(self, d, h):
        """d by other code of image h that makes it: that code in the new cache makes the new
        address (a class, a selector or a constant's slot)."""
        import numpy as np
        old, new = self.old, self.new
        tv, ts = old.text(h)
        w = np.frombuffer(old.read(tv, ts), dtype="<u4")
        idx = np.nonzero((w & 0x9F000000) == 0x90000000)[0]
        imm = ((w[idx] >> 29) & 3) | ((w[idx] >> 3) & 0x1FFFFC)
        imm = np.where(imm & 0x100000, imm.astype(np.int64) - 0x200000, imm.astype(np.int64))
        pages = ((tv + idx.astype(np.int64) * 4) >> 12 << 12) + (imm << 12)
        found = {}
        for i in idx[pages == (d & ~0xFFF)][:40]:
            reg = int(w[i]) & 31
            for k in range(1, 7):
                if i + k >= len(w):
                    break
                x = int(w[i + k])
                if uses_page(x, reg) and (d & ~0xFFF) + lo12(x) == d:
                    ns, _ = port_code(old, new, tv + 4 * int(i))
                    if ns is not None:
                        got = addresses_made(new, ns, k + 1).get(k)
                        if got is not None:
                            found[got] = found.get(got, 0) + 1
                    break
            if found and max(found.values()) >= 2:
                break
        if found:
            best = max(found, key=found.get)
            return best, f"made the same way by other code ({found[best]} of {sum(found.values())} agree)"
        return None, "CHECK: address made nowhere near"

    def port(self, p):
        old, new = self.old, self.new
        a, words = p["Addr"], p["Words"]
        n = max(len(words), len(p["Expect"] or []))
        notes = []
        na, how = port_code(old, new, a)
        if na is None:
            return None, [f"CHECK: site not found ({how})"]
        self.delta = na - a
        notes.append(f"site {how} [{new.symbol(na)}]")
        if hashlib.sha256(old.read(a, 4 * len(words))).hexdigest() != p["Sum"] and p["Sum"]:
            notes.append("old code is not the one the patch was made for")
        before = tokens(old, a - 32, n + 16)
        after = tokens(new, na - 32, n + 16)
        if before != after:
            diff = [k - 8 for k, (x, y) in enumerate(zip(before, after)) if x != y]
            notes.append(f"CHECK: the code around it differs at words {diff}")
        out, pages = [], {}
        # Pages an ADRP of the original code just before the patch put in a register, for an
        # ADD or a load among the words: in the new code, the ADRP at the same place.
        for k in range(6, 0, -1):
            ow, nw = old.words(a - 4 * k, 1)[0], new.words(na - 4 * k, 1)[0]
            if is_adrp(ow) and is_adrp(nw) and ow & 31 == nw & 31:
                pages[ow & 31] = (None, adrp_page(a - 4 * k, ow), adrp_page(na - 4 * k, nw))
        for i, w in enumerate(words):
            pc, npc = a + 4 * i, na + 4 * i
            if is_b(w):
                t = branch_target(pc, w)
                nt, why = self.target(t, npc)
                if nt is None:
                    notes.append(f"CHECK word {i}: branch to {t:#x} [{old.symbol(t)}]: {why}")
                    out.append(None)
                    continue
                if abs(nt - npc) >= BL_REACH:
                    notes.append(f"CHECK word {i}: {nt:#x} is out of a branch's reach")
                    out.append(None)
                    continue
                notes.append(f"word {i}: {'bl' if w >> 31 else 'b'} {t:#x} -> {nt:#x} ({why})")
                out.append(enc_b(npc, w, nt))
            elif is_cb(w) or is_tb(w) or is_bcond(w):
                t = cond_target(pc, w)
                nt, why = self.target(t, npc)
                reach = 1 << 15 if is_tb(w) else 1 << 20
                if nt is None or abs(nt - npc) >= reach:
                    notes.append(f"CHECK word {i}: conditional branch to {t:#x}: {why if nt is None else 'out of reach'}")
                    out.append(None)
                    continue
                out.append(enc_cond(npc, w, nt))
            elif is_adrp(w):
                pages[w & 31] = (i, adrp_page(pc, w), None)
                out.append(w)  # made with its pair below
            elif (w >> 5) & 31 in pages and uses_page(w, (w >> 5) & 31):
                j, page, npage = pages[(w >> 5) & 31]
                d = page + lo12(w)
                nd, why = self.data(d, a, na)
                if nd is None:
                    notes.append(f"CHECK words {j},{i}: address {d:#x} [{old.symbol(d)}]: {why}")
                    out.append(None)
                    continue
                if j is None and nd & ~0xFFF != npage:
                    notes.append(f"CHECK word {i}: {nd:#x} is not on the page the code before it makes")
                    out.append(None)
                    continue
                notes.append(f"words {j},{i}: {d:#x} -> {nd:#x} ({why})")
                if j is not None:
                    out[j] = enc_adrp(na + 4 * j, words[j], nd & ~0xFFF)
                out.append(set_lo12(w, nd & 0xFFF))
            else:
                out.append(w)
        p2 = dict(p, Addr=na, Words=out)
        if p["Sub"]:
            p2["Sub"] = new.subcache(na)  # the file fwprep checks the CPU-only words in
            if p2["Sub"] != p["Sub"]:
                notes.append(f"in {p2['Sub']}, not {p['Sub']}")
        if None not in out:
            p2["Sum"] = hashlib.sha256(new.read(na, 4 * len(words))).hexdigest() if p["Sum"] else ""
            if p["Expect"]:
                p2["Expect"] = new.words(na, len(p["Expect"]))
                if p2["Expect"] != p["Expect"]:
                    notes.append(f"CHECK: expect {p['Expect']} is {p2['Expect']} here")
        return p2, notes


def go(p):
    f = []
    if p["Sub"]:
        f.append(f'cpuSubcache: "{p["Sub"]}"')
    for k, name in (("PadCPU", "padCPU"), ("CPUApp", "cpuApp"), ("Always", "always"), ("Phone", "phone"),
                    ("AlsoPad", "alsoPad")):
        if p.get(k):
            f.append(f"{name}: true")
    head = ", ".join([f"addr: {p['Addr']:#X}".replace("0X", "0x")] + f)
    if p.get("Expect"):
        head += ", expect: []uint32{" + ", ".join(f"{w:#010X}".replace("0X", "0x") for w in p["Expect"]) + "}"
    if p.get("Sum"):
        head += f', sum: "{p["Sum"]}"'
    words = ", ".join("?" if w is None else f"{w:#010X}".replace("0X", "0x") for w in p["Words"])
    return "\t{" + head + ",\n\t\twords: []uint32{" + words + "}},"


def main(argv):
    if len(argv) < 4:
        sys.exit(__doc__)
    old, new = Cache(argv[0]), Cache(argv[1])
    patches = json.load(open(argv[2]))[argv[3]]
    if argv[4:]:
        only = {int(x, 16) for x in argv[4:]}
        patches = [p for p in patches if p["Addr"] in only]
    print(f"// old cache {old.uuid}, new cache {new.uuid}")
    porter = Porter(old, new)
    for p in patches:
        p2, notes = porter.port(p)
        print(f"\t// from {p['Addr']:#x}: " + "; ".join(notes))
        if p2:
            print(go(p2))


if __name__ == "__main__":
    main(sys.argv[1:])
