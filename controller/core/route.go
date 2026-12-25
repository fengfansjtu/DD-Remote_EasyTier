// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package core

import (
	"context"
	"net/netip"
	"net/url"
	"slices"
	"time"
)

func (ps *proxySet) endpoint(address string) string {
	addr, err := netip.ParseAddr(address)
	if err != nil {
		return ""
	}
	ps.mu.Lock()
	p := ps.byIP[addr]
	ps.mu.Unlock()
	if p == nil {
		return ""
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.target.Hostname()
}

const (
	routeProbeTimeout   = 3500 * time.Millisecond
	routeConfirmDelay   = 400 * time.Millisecond
	routeConfirmTimeout = 1500 * time.Millisecond
	routeRequestTimeout = routeProbeTimeout + routeConfirmDelay + routeConfirmTimeout + 500*time.Millisecond
)

func (ps *proxySet) reroute(ctx context.Context, address string) (string, bool) {
	anchor, err := netip.ParseAddr(address)
	if err != nil || ps.hub == nil {
		return "", false
	}
	expected := ps.pinFor(address)
	ps.mu.Lock()
	p := ps.byIP[anchor]
	ps.mu.Unlock()
	if p == nil || expected == "" || !p.routeMu.TryLock() {
		return "", false
	}
	defer p.routeMu.Unlock()
	p.mu.Lock()
	previous := p.target
	current := previous.Hostname()
	p.mu.Unlock()
	target := ps.findRoute(ctx, anchor, current, expected, false)
	if ctx.Err() != nil || target == nil {
		return "", false
	}
	p.mu.Lock()
	active := p.active > 0
	p.mu.Unlock()
	// Discovery and presence probes can flicker while the control socket is
	// still serving traffic. Confirm a LAN change independently, but let a
	// disconnected viewer use the first available route immediately.
	if active && current != target.Hostname() {
		oldAddr, _ := netip.ParseAddr(current)
		newAddr, _ := netip.ParseAddr(target.Hostname())
		isLAN := func(addr netip.Addr) bool {
			return lanAddress(addr) && (ps.easytier == nil || !ps.easytier.OwnsIP(addr))
		}
		leavingLAN := isLAN(oldAddr)
		if leavingLAN || isLAN(newAddr) {
			select {
			case <-ctx.Done():
				return "", false
			case <-time.After(routeConfirmDelay):
			}
			check := target.Hostname()
			if leavingLAN {
				check = current
			}
			probe, cancel := context.WithTimeout(ctx, routeConfirmTimeout)
			pin, err := ps.probeKey(probe, check)
			cancel()
			if ctx.Err() != nil {
				return "", false
			}
			// Stay on LAN if it recovered. Only promote a new LAN path
			// if the same phone answered both times.
			reachable := err == nil && pin == expected
			if (leavingLAN && reachable) || (!leavingLAN && !reachable) {
				return current, false
			}
		}
	}
	return ps.setRoute(anchor, p, previous, target)
}

// A viewer is opened only after a reachable endpoint has proved the phone's identity.
func (ps *proxySet) findRoute(ctx context.Context, anchor netip.Addr, current, expected string, connecting bool) *url.URL {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	pins := make(map[string]string)
	for _, entry := range ps.allPins() {
		pins[entry.IP] = entry.Pin
	}

	ps.hub.mu.Lock()
	phones := ps.hub.phonesLocked()
	ps.hub.mu.Unlock()
	if connecting {
		// A paired address can answer before LAN discovery or before EasyTier publishes a peer list.
		for ip, pin := range pins {
			if pin != expected || slices.ContainsFunc(phones, func(p phone) bool { return p.IP == ip }) {
				continue
			}
			addr, _ := netip.ParseAddr(ip)
			p := phone{IP: ip}
			if ps.easytier != nil && ps.easytier.OwnsIP(addr) {
				p.Route = "direct"
				p.TailnetPeer = true
			} else if lanAddress(addr) {
				p.Route = "lan"
			}
			phones = append(phones, p)
		}
	}
	// Discovery can expire while a session over the same Wi-Fi still works.
	// Probe the current LAN address before switching away from it.
	if addr, err := netip.ParseAddr(current); !connecting && err == nil && lanAddress(addr) &&
		(ps.easytier == nil || !ps.easytier.OwnsIP(addr)) &&
		!slices.ContainsFunc(phones, func(p phone) bool { return p.IP == current && p.Online && p.Route == "lan" }) {
		phones = append(phones, phone{IP: current, Online: true, Route: "lan"})
	}
	// Prefer an available LAN route. On the same transport, keep a working endpoint.
	slices.SortStableFunc(phones, func(a, b phone) int {
		rank := func(p phone) int {
			if p.Route == "lan" {
				if p.IP == current {
					return 0
				}
				if pins[p.IP] == expected {
					return 1
				}
				return 2
			}
			if p.IP == current {
				return 3
			}
			if pins[p.IP] == expected {
				return 4
			}
			return 5
		}
		return rank(a) - rank(b)
	})
	type probeResult struct {
		index int
		ok    bool
	}
	results := make(chan probeResult, len(phones))
	var targets []*url.URL
	var token string
	if connecting && ps.tokens != nil {
		token = ps.tokens.get(expected)
	}
	for _, phone := range phones {
		if !phone.Online && (!connecting || pins[phone.IP] != expected) {
			continue
		}
		if !connecting && anchor.IsValid() && ps.easytier != nil && ps.easytier.OwnsIP(anchor) && phone.Route != "lan" {
			continue
		}
		if known := pins[phone.IP]; known != "" && known != expected {
			continue
		}
		_, target, err := phoneTarget(phone.IP)
		if err != nil {
			continue
		}
		idx := len(targets)
		targets = append(targets, target)
		go func(i int, ip string) {
			// Allow dialLan's 3s wake window to finish for a locked phone on Wi-Fi; any faster route still wins after the 400ms grace period.
			timeout := routeProbeTimeout
			if connecting {
				timeout = max(presenceTimeout(ip), 8*time.Second)
			}
			pctx, pcancel := context.WithTimeout(ctx, timeout)
			defer pcancel()
			if token != "" {
				answer := ps.awaitPresence(pctx, ip, expected, token)
				if answer == presenceConfirmed && ctx.Err() == nil && ps.pinFor(ip) == expected && ps.tokens.get(expected) == token {
					ps.hub.markPresent(ip)
				}
				// A host with the right key can also answer that it needs to pair again.
				results <- probeResult{index: i, ok: answer == presenceConfirmed || answer == presenceUnpaired}
				return
			}
			pin, err := ps.probeKey(pctx, ip)
			results <- probeResult{index: i, ok: err == nil && pin == expected}
		}(idx, phone.IP)
		if len(targets) == 12 {
			break
		}
	}
	// Pick the highest-ranked candidate that responds. If a lower-ranked route (e.g., Tailscale) is already ready
	// while a higher-ranked route (e.g., a blackholed LAN IP) has not answered, wait only a brief grace window
	// before switching to the ready route instead of stalling for the full probe timeout.
	done := make([]bool, len(targets))
	remaining := len(targets)
	bestOK := -1
	var grace <-chan time.Time
	var graceTimer *time.Timer
	defer func() {
		if graceTimer != nil {
			graceTimer.Stop()
		}
	}()
	for remaining > 0 {
		// Check whether every candidate ranked ahead of bestOK has already finished.
		if bestOK >= 0 {
			higherPending := false
			for i := 0; i < bestOK; i++ {
				if !done[i] {
					higherPending = true
					break
				}
			}
			if !higherPending {
				return targets[bestOK]
			}
			if graceTimer == nil {
				graceTimer = time.NewTimer(400 * time.Millisecond)
				grace = graceTimer.C
			}
		}
		select {
		case <-ctx.Done():
			return nil
		case <-grace:
			if bestOK >= 0 {
				return targets[bestOK]
			}
		case r := <-results:
			remaining--
			done[r.index] = true
			if r.ok && (bestOK < 0 || r.index < bestOK) {
				bestOK = r.index
			}
		}
	}
	if bestOK >= 0 {
		return targets[bestOK]
	}
	return nil
}

func (ps *proxySet) setRoute(anchor netip.Addr, p *proxy, previous, target *url.URL) (string, bool) {
	ps.mu.Lock()
	if ps.byIP[anchor] != p {
		ps.mu.Unlock()
		return "", false
	}
	p.mu.Lock()
	// A fresh connection can select a route while a background probe waits.
	if previous != nil && p.target != previous {
		p.mu.Unlock()
		ps.mu.Unlock()
		return "", false
	}
	changed := p.target.Host != target.Host
	p.target = target
	p.mu.Unlock()
	ps.mu.Unlock()
	if changed {
		p.transport.CloseIdleConnections()
	}
	return target.Hostname(), changed
}
