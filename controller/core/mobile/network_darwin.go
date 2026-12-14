// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

//go:build darwin && !android

package ddcore

// iOS triggers a refresh via NWPathMonitor whenever the network path updates.
func setNetwork(_, _ string) bool {
	return true
}

func prepare(string) {}
