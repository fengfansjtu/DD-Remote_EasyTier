// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

//go:build darwin && !android

package ddcore

import "tailscale.com/net/netmon"

// iOS does not tell an app's native code that it moved to another network (Wi-Fi to mobile data, say), and the
// routing table it may read keeps the old interface as the default. The app watches the network with
// NWPathMonitor and names the interface it now uses; Tailscale's own Apple apps feed it in the same way.
func setNetwork(_, defaultInterface string) bool {
	netmon.UpdateLastKnownDefaultRouteInterface(defaultInterface)
	// Always look again: the interface may be the same while its addresses changed, or the app was suspended
	// while the network changed. Tailscale reports a change only when it finds one.
	return true
}

func prepare(string) {}
