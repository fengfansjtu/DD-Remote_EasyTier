// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package core

import "testing"

func TestNewerStableReleaseEasyTier(t *testing.T) {
	cases := []struct {
		incoming  string
		installed string
		want      bool
	}{
		{"0.3.2-easytier", "0.3.2-easytier", false},
		{"0.3.2-easytier", "0.3.1-easytier", true},
		{"0.3.2-easytier.1", "0.3.2-easytier", true},
		{"0.3.2-easytier.10", "0.3.2-easytier.2", true},
		{"0.3.2-easytier", "0.3.2-easytier.1", false},
		{"0.3.3-easytier", "0.3.2-easytier.9", true},
		{"0.3.2-easytier", "0.3.2-dev", true},
		{"0.3.2-easytier", "0.3.2-rc.1", true},
		{"0.3.2", "0.3.1", true},
		{"0.3.2", "0.3.2", false},
		{"0.3.2-dev", "0.3.1-easytier", false},
	}
	for _, tc := range cases {
		if got := newerStableRelease(tc.incoming, tc.installed); got != tc.want {
			t.Errorf("newerStableRelease(%q, %q) = %v, want %v", tc.incoming, tc.installed, got, tc.want)
		}
	}
}

func TestReleaseManifestValidEasyTier(t *testing.T) {
	m := releaseManifest{
		Tag:     "v0.3.2-easytier",
		Version: "0.3.2-easytier",
		Notes:   map[string]string{"en": "Release notes", "zh": "更新说明"},
	}
	if !m.valid() {
		t.Fatalf("expected %+v to be valid", m)
	}
	m.Version = "0.3.2-easytier.1"
	m.Tag = "v0.3.2-easytier.1"
	if !m.valid() {
		t.Fatalf("expected %+v to be valid", m)
	}
	if releaseBase != "https://github.com/fengfansjtu/DD-Remote_EasyTier/releases/" {
		t.Fatalf("unexpected releaseBase: %s", releaseBase)
	}
}
