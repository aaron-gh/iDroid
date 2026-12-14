// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"bytes"
	"flag"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"syscall"
)

// fwprep sym -cache DIR ADDR...: for each guest address, the shared cache image it is in and
// the nearest exported symbol at or below it, for the backtraces ikernel logs (kill -30). It
// reads the cache read-only and runs on the device, beside the prepared cache.

type symMapping struct {
	addr, size, foff uint64
	file             int
}

type symImage struct {
	addr uint64
	path string
}

type symCache struct {
	files  [][]byte
	maps   []symMapping
	images []symImage
}

func openSymCache(dir string) (*symCache, error) {
	names, err := filepath.Glob(filepath.Join(dir, "dyld_shared_cache_arm64e*"))
	if err != nil {
		return nil, err
	}
	c := &symCache{}
	main := -1
	for _, name := range names {
		base := filepath.Base(name)
		if !cacheFileName.MatchString(base) {
			continue
		}
		f, err := os.Open(name)
		if err != nil {
			return nil, err
		}
		st, err := f.Stat()
		if err != nil || st.Size() < 0x200 {
			f.Close()
			continue
		}
		b, err := syscall.Mmap(int(f.Fd()), 0, int(st.Size()), syscall.PROT_READ, syscall.MAP_SHARED)
		f.Close()
		if err != nil {
			return nil, err
		}
		ms, err := plainMappings(b)
		if err != nil {
			return nil, fmt.Errorf("%s: %v", base, err)
		}
		i := len(c.files)
		c.files = append(c.files, b)
		for _, m := range ms {
			c.maps = append(c.maps, symMapping{m.addr, m.size, m.foff, i})
		}
		if base == "dyld_shared_cache_arm64e" {
			main = i
		}
	}
	if main < 0 {
		return nil, fmt.Errorf("no dyld_shared_cache_arm64e in %s", dir)
	}
	b := c.files[main]
	size := uint64(len(b))
	off, count := uint64(le.Uint32(b[0x1C0:])), uint64(le.Uint32(b[0x1C4:]))
	if count == 0 {
		off, count = uint64(le.Uint32(b[0x18:])), uint64(le.Uint32(b[0x1C:]))
	}
	if off+count*32 > size {
		return nil, fmt.Errorf("image table outside the main file")
	}
	for i := uint64(0); i < count; i++ {
		e := b[off+i*32:]
		p := uint64(le.Uint32(e[24:]))
		if p >= size {
			continue
		}
		name, _, _ := bytes.Cut(b[p:min(p+1024, size)], []byte{0})
		c.images = append(c.images, symImage{le.Uint64(e), string(name)})
	}
	sort.Slice(c.images, func(i, j int) bool { return c.images[i].addr < c.images[j].addr })
	return c, nil
}

// at is the cache's bytes from addr on, at most n of them, or nil where no mapping has it.
func (c *symCache) at(addr, n uint64) []byte {
	for _, m := range c.maps {
		if addr >= m.addr && addr < m.addr+m.size {
			start := m.foff + (addr - m.addr)
			b := c.files[m.file]
			if start >= uint64(len(b)) {
				return nil
			}
			end := min(start+min(n, m.addr+m.size-addr), uint64(len(b)))
			return b[start:end]
		}
	}
	return nil
}

func uleb(b []byte, i int) (uint64, int) {
	var v uint64
	var shift uint
	for i < len(b) {
		x := b[i]
		i++
		v |= uint64(x&0x7f) << shift
		if x&0x80 == 0 {
			return v, i
		}
		shift += 7
		if shift > 63 {
			break
		}
	}
	return v, -1
}

// lookup is the image of addr and its nearest export at or below it.
func (c *symCache) lookup(addr uint64) string {
	i := sort.Search(len(c.images), func(i int) bool { return c.images[i].addr > addr }) - 1
	if i < 0 {
		return "?"
	}
	img := c.images[i]
	base := filepath.Base(img.path)
	h := c.at(img.addr, 32)
	if len(h) < 32 || le.Uint32(h) != 0xFEEDFACF {
		return fmt.Sprintf("%s+%#x", base, addr-img.addr)
	}
	ncmds, sizeofcmds := le.Uint32(h[16:]), uint64(le.Uint32(h[20:]))
	cmds := c.at(img.addr+32, sizeofcmds)
	if uint64(len(cmds)) < sizeofcmds {
		return fmt.Sprintf("%s+%#x", base, addr-img.addr)
	}
	var textEnd, leAddr, leOff, trieOff, trieSize uint64
	for p, k := uint64(0), uint32(0); k < ncmds && p+8 <= sizeofcmds; k++ {
		cmd, size := le.Uint32(cmds[p:]), uint64(le.Uint32(cmds[p+4:]))
		if size < 8 || p+size > sizeofcmds {
			break
		}
		lc := cmds[p : p+size]
		switch cmd {
		case lcSegment64:
			if size >= 72 {
				seg := string(bytes.TrimRight(lc[8:24], "\x00"))
				vm, vmsize, fileoff := le.Uint64(lc[24:]), le.Uint64(lc[32:]), le.Uint64(lc[40:])
				if seg == "__TEXT" {
					textEnd = vm + vmsize
				} else if seg == "__LINKEDIT" {
					leAddr, leOff = vm, fileoff
				}
			}
		case 0x80000033: // LC_DYLD_EXPORTS_TRIE
			if size >= 16 {
				trieOff, trieSize = uint64(le.Uint32(lc[8:])), uint64(le.Uint32(lc[12:]))
			}
		case 0x80000022, 0x22: // LC_DYLD_INFO(_ONLY): the export trie's fields
			if size >= 48 && trieSize == 0 {
				trieOff, trieSize = uint64(le.Uint32(lc[40:])), uint64(le.Uint32(lc[44:]))
			}
		}
		p += size
	}
	if textEnd != 0 && addr >= textEnd {
		return fmt.Sprintf("%s+%#x (past __TEXT)", base, addr-img.addr)
	}
	if trieSize == 0 || leAddr == 0 || trieOff < leOff {
		return fmt.Sprintf("%s+%#x", base, addr-img.addr)
	}
	trie := c.at(leAddr+trieOff-leOff, trieSize)
	want := addr - img.addr
	best, bestName := uint64(0), ""
	var walk func(node int, prefix string, depth int)
	walk = func(node int, prefix string, depth int) {
		if node < 0 || node >= len(trie) || depth > 128 {
			return
		}
		term, i := uleb(trie, node)
		if i < 0 {
			return
		}
		if term > 0 {
			flags, j := uleb(trie, i)
			if j > 0 && flags&0x8 == 0 { // not a re-export
				off, _ := uleb(trie, j)
				if off <= want && off >= best {
					best, bestName = off, prefix
				}
			}
		}
		i += int(term)
		if i >= len(trie) {
			return
		}
		n := int(trie[i])
		i++
		for k := 0; k < n && i < len(trie); k++ {
			e := bytes.IndexByte(trie[i:], 0)
			if e < 0 {
				return
			}
			edge := string(trie[i : i+e])
			i += e + 1
			child, next := uleb(trie, i)
			if next < 0 {
				return
			}
			i = next
			walk(int(child), prefix+edge, depth+1)
		}
	}
	walk(0, "", 0)
	if bestName == "" {
		return fmt.Sprintf("%s+%#x", base, want)
	}
	return fmt.Sprintf("%s %s+%#x", base, bestName, want-best)
}

func symCmd(args []string) error {
	fl := flag.NewFlagSet("sym", flag.ExitOnError)
	dir := fl.String("cache", "", "the directory of dyld_shared_cache_arm64e and its subcaches")
	fl.Parse(args)
	if *dir == "" || fl.NArg() == 0 {
		usage()
	}
	c, err := openSymCache(*dir)
	if err != nil {
		return err
	}
	for _, a := range fl.Args() {
		v, err := strconv.ParseUint(strings.TrimPrefix(a, "0x"), 16, 64)
		if err != nil {
			fmt.Printf("%s ?\n", a)
			continue
		}
		v &= 0x0000007FFFFFFFFF // pointer authentication bits
		fmt.Printf("%#x %s\n", v, c.lookup(v))
	}
	return nil
}
