// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"encoding/json"
	"os"
	"testing"
)

// TestDumpPatches writes the code patch lists as JSON to the file DUMP_PATCHES names, for
// fw/port_patches.py: `DUMP_PATCHES=FILE go test -run DumpPatches`. Skipped without it.
func TestDumpPatches(t *testing.T) {
	out := os.Getenv("DUMP_PATCHES")
	if out == "" {
		t.Skip("DUMP_PATCHES not set")
	}
	type patch struct {
		Addr    uint64
		Words   []uint32
		Expect  []uint32
		Sum     string
		Sub     string
		PadCPU  bool
		CPUApp  bool
		Always  bool
		Phone   bool
		AlsoPad bool
	}
	dump := func(ps []codePatch) []patch {
		var r []patch
		for _, p := range ps {
			r = append(r, patch{p.addr, p.words, p.expect, p.sum, p.cpuSubcache, p.padCPU, p.cpuApp,
				p.always, p.phone, p.alsoPad})
		}
		return r
	}
	b, err := json.MarshalIndent(map[string][]patch{"24B156": dump(codePatches), "27.3": dump(codePatches27_3)}, "", " ")
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(out, b, 0o644); err != nil {
		t.Fatal(err)
	}
}
