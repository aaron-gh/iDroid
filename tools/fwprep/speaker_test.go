// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"os"
	"path/filepath"
	"testing"
)

func TestBypassSpeakerProtection(t *testing.T) {
	root := t.TempDir()
	dir := filepath.Join(root, "Library/Audio/Tunings/AID1/VAD")
	if err := os.MkdirAll(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	strip := map[string]any{"strips": []any{map[string]any{"effects": []any{
		map[string]any{"displayname": "AUControlFreak", "bypass": uint64(0)},
		map[string]any{"displayname": "AUXTC", "bypass": uint64(0)},
		map[string]any{"displayname": "AUDCBlocker", "bypass": uint64(0)},
	}}}}
	path := filepath.Join(dir, "speaker_general.austrip")
	if err := writePlist(path, strip); err != nil {
		t.Fatal(err)
	}
	other := filepath.Join(dir, "receiver_general.austrip")
	if err := writePlist(other, strip); err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 2; i++ { // a second run changes nothing
		if err := bypassSpeakerProtection(root); err != nil {
			t.Fatal(err)
		}
	}
	effects := readDict(t, path)["strips"].([]any)[0].(map[string]any)["effects"].([]any)
	want := map[string]uint64{"AUControlFreak": 1, "AUXTC": 1, "AUDCBlocker": 0}
	for _, e := range effects {
		m := e.(map[string]any)
		if got := m["bypass"].(uint64); got != want[m["displayname"].(string)] {
			t.Errorf("%s bypass %d", m["displayname"], got)
		}
	}
	for _, e := range readDict(t, other)["strips"].([]any)[0].(map[string]any)["effects"].([]any) {
		if e.(map[string]any)["bypass"].(uint64) != 0 {
			t.Errorf("non-speaker strip changed")
		}
	}
}
