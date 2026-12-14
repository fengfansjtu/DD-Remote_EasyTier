// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package ddcore

import (
	"os"
	"path/filepath"

	core "ybblab/ddremote-core"
)

func setNetwork(interfaces, defaultInterface string) bool {
	changed := core.SetAndroidInterfaces(interfaces)
	return changed || defaultInterface != ""
}

// prepare gives the core a temporary directory: an Android app's process has no TMPDIR, and the default one is not
// the app's to write.
func prepare(dir string) {
	if os.Getenv("TMPDIR") == "" {
		tmp := filepath.Join(dir, "tmp")
		if os.MkdirAll(tmp, 0o700) == nil {
			os.Setenv("TMPDIR", tmp)
		}
	}
}
