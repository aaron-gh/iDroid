// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"fmt"
	"os"
	"path/filepath"

	"github.com/blacktop/go-plist"
)

// The speaker's protection units need the speaker's Thiele-Small calibration, which a phone's
// boot loader puts into the device tree (IODeviceTree:/product/audio speaker-thiele-small-N)
// and iDroid's device tree does not have. Without it audiomxd's speaker DSP graph throws a C++
// exception at every IO cycle (CADSPGraphProcessPCMData), about 200 a second, and each one is
// unwound through dyld's image table: about half a processor while sound plays. The units stay
// in the graph (the speaker chain plays nothing without AUControlFreak) and are bypassed in
// the graph's unit strips. Sound goes to Android's speaker, which has its own protection.
var speakerBypassUnits = map[string]bool{"AUControlFreak": true, "AUXTC": true}

// bypassSpeakerProtection sets bypass on speakerBypassUnits in every speaker_*.austrip of
// the root's audio tunings. Files it cannot read as a strip are left as they are.
func bypassSpeakerProtection(root string) error {
	paths, err := filepath.Glob(filepath.Join(root, "Library/Audio/Tunings/*/VAD/speaker_*.austrip"))
	if err != nil {
		return err
	}
	for _, p := range paths {
		raw, err := os.ReadFile(p)
		if err != nil {
			return err
		}
		doc := map[string]any{}
		if _, err := plist.Unmarshal(raw, &doc); err != nil {
			continue
		}
		changed := false
		strips, _ := doc["strips"].([]any)
		for _, s := range strips {
			strip, _ := s.(map[string]any)
			effects, _ := strip["effects"].([]any)
			for _, e := range effects {
				effect, _ := e.(map[string]any)
				name, _ := effect["displayname"].(string)
				if !speakerBypassUnits[name] {
					continue
				}
				if b, ok := effect["bypass"].(uint64); ok && b == 1 {
					continue
				}
				effect["bypass"] = uint64(1)
				changed = true
			}
		}
		if !changed {
			continue
		}
		tmp := p + ".tmp"
		if err := writePlist(tmp, doc); err != nil {
			return fmt.Errorf("%s: %v", p, err)
		}
		if err := os.Rename(tmp, p); err != nil {
			return err
		}
	}
	return nil
}
