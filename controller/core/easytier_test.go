// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package core

import (
	"bufio"
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestParseEasyTierInvite(t *testing.T) {
	pin := strings.Repeat("ab", 32)
	raw := fmt.Sprintf(
		"ddremote://easytier?v=1&ip=10.126.126.2&key=%s&code=123456&net=my-mesh&sec=supersecret&peers=tcp://127.0.0.1:11010,udp://127.0.0.1:11010",
		pin,
	)
	inv, err := parseEasyTierInvite(raw)
	if err != nil {
		t.Fatalf("parseEasyTierInvite failed: %v", err)
	}
	if inv.ip != "10.126.126.2" || inv.pin != pin || inv.code != "123456" {
		t.Fatalf("unexpected invite identity fields: %+v", inv.lanInvite)
	}
	if inv.config.NetworkName != "my-mesh" || inv.config.NetworkSecret != "supersecret" {
		t.Fatalf("unexpected mesh config: %+v", inv.config)
	}
	if len(inv.config.Peers) != 2 || inv.config.Peers[0] != "tcp://127.0.0.1:11010" || inv.config.Peers[1] != "udp://127.0.0.1:11010" {
		t.Fatalf("unexpected peers: %v", inv.config.Peers)
	}

	if _, err := parseEasyTierInvite("ddremote://easytier?v=1&ip=10.126.126.2&key=" + pin + "&code=123456"); err == nil {
		t.Fatal("expected error when net and sec are missing")
	}
}

func TestEasyTierSealedPersistence(t *testing.T) {
	dir := t.TempDir()
	var key [32]byte
	if _, err := rand.Read(key[:]); err != nil {
		t.Fatal(err)
	}
	h := newHub("test")
	node, err := newEasyTierNode(dir, "/nonexistent/helper", "dd-remote-ctl-test", key[:], h)
	if err != nil {
		t.Fatal(err)
	}
	defer node.Stop()

	_ = node.Configure(EasyTierConfig{
		NetworkName:   "test-net-name",
		NetworkSecret: "very-secret-passphrase",
		Peers:         []string{"tcp://127.0.0.1:11010"},
	})

	sealedBytes, err := os.ReadFile(filepath.Join(dir, easyTierFileName))
	if err != nil {
		t.Fatalf("expected sealed config file: %v", err)
	}
	if bytes.Contains(sealedBytes, []byte("very-secret-passphrase")) || bytes.Contains(sealedBytes, []byte("test-net-name")) {
		t.Fatal("sealed config file must not contain plaintext config")
	}

	reloaded, err := newEasyTierNode(dir, "/nonexistent/helper", "dd-remote-ctl-test", key[:], h)
	if err != nil {
		t.Fatal(err)
	}
	summary := reloaded.ConfigSummary()
	if summary["configured"] != true || summary["networkName"] != "test-net-name" || summary["hasSecret"] != true {
		t.Fatalf("unexpected reloaded summary: %+v", summary)
	}

	if err := reloaded.Disconnect(); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(dir, easyTierFileName)); !os.IsNotExist(err) {
		t.Fatalf("expected sealed file to be removed after Disconnect, got err=%v", err)
	}
}

// fakeHelper is an easyTierNode whose helper is a shell script. Each start appends a line to the returned file.
func fakeHelper(t *testing.T, body string) (*easyTierNode, func() int) {
	t.Helper()
	if runtime.GOOS == "windows" {
		t.Skip("the fake helper is a shell script")
	}
	dir := t.TempDir()
	helper, starts := filepath.Join(dir, "helper"), filepath.Join(dir, "starts")
	script := "#!/bin/sh\necho s >> '" + starts + "'\n" + body
	if err := os.WriteFile(helper, []byte(script), 0o755); err != nil {
		t.Fatal(err)
	}
	node, err := newEasyTierNode(dir, helper, "dd-remote-ctl-test", make([]byte, 32), newHub("test"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(node.Stop)
	return node, func() int {
		data, _ := os.ReadFile(starts)
		return bytes.Count(data, []byte("\n"))
	}
}

const fakeHelperUp = `read init
echo '{"type":"up","ips":["10.126.126.5"],"dialAddr":"127.0.0.1:1","online":true,"peers":[]}'
while read line; do case "$line" in *stop*) exit 0;; esac; done
`

func eventually(t *testing.T, within time.Duration, what string, ok func() bool) {
	t.Helper()
	for deadline := time.Now().Add(within); !ok(); time.Sleep(20 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting: %s", what)
		}
	}
}

func TestEasyTierConfigureReturnsWhenHelperDies(t *testing.T) {
	node, _ := fakeHelper(t, "exit 1\n")
	for i := 0; i < 50; i++ {
		done := make(chan struct{})
		go func() {
			defer close(done)
			_ = node.Configure(EasyTierConfig{NetworkName: "net", NetworkSecret: "secret"})
		}()
		select {
		case <-done:
		case <-time.After(5 * time.Second):
			t.Fatalf("Configure hung on attempt %d", i)
		}
	}
}

func TestEasyTierRestartsAfterExit(t *testing.T) {
	marker := filepath.Join(t.TempDir(), "network-is-back")
	node, starts := fakeHelper(t, "if [ ! -e '"+marker+"' ]; then read init; echo '{\"type\":\"error\",\"message\":\"no virtual IP\"}'; exit 1; fi\n"+fakeHelperUp)
	if err := node.Configure(EasyTierConfig{NetworkName: "net", NetworkSecret: "secret"}); err != nil {
		t.Fatal(err)
	}
	eventually(t, 5*time.Second, "an automatic retry", func() bool { return starts() >= 2 })
	eventually(t, 5*time.Second, "the retry to fail", func() bool {
		node.mu.Lock()
		defer node.mu.Unlock()
		return node.cmd == nil && node.retry != nil
	})
	if err := os.WriteFile(marker, nil, 0o600); err != nil {
		t.Fatal(err)
	}
	// The next retry is four seconds away. A network change must not wait for it.
	before := time.Now()
	node.Refresh(context.Background())
	eventually(t, 3*time.Second, "the helper to come up", node.IsRunning)
	if waited := time.Since(before); waited > 2*time.Second {
		t.Fatalf("Refresh waited %v for the scheduled retry", waited)
	}
}

func TestEasyTierWaitsForTheDevice(t *testing.T) {
	node, _ := fakeHelper(t, `read init
echo '{"type":"up","ips":["10.126.126.5"],"dialAddr":"127.0.0.1:1","online":true,"peers":[]}'
sleep 0.5
echo '{"type":"status","ips":["10.126.126.5"],"online":true,"peers":[{"name":"dd-remote-phone","ip":"10.126.126.2","online":true}]}'
while read line; do case "$line" in *stop*) exit 0;; esac; done
`)
	device, other := netip.MustParseAddr("10.126.126.2"), netip.MustParseAddr("10.126.126.9")
	node.RememberPeerIP(device.String()) // Paired before; that does not make it reachable.
	if !node.OwnsIP(device) || node.OwnsIP(other) {
		t.Fatal("while the network is down only paired devices belong to it")
	}
	if err := node.Configure(EasyTierConfig{NetworkName: "net", NetworkSecret: "secret"}); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if err := node.WaitReady(ctx, device.String()); err != nil {
		t.Fatal(err)
	}
	node.mu.Lock()
	seen := node.livePeers[device.String()]
	node.mu.Unlock()
	if !seen || ctx.Err() != nil {
		t.Fatal("pairing would start before the helper sees the device")
	}
	if !node.OwnsIP(other) {
		t.Fatal("an address typed for this network must go through it")
	}
	node.Stop()
	if node.OwnsIP(other) || !node.OwnsIP(device) {
		t.Fatal("a stopped network must leave the rest of its range to the local network")
	}
}

func TestEasyTierNetworkChange(t *testing.T) {
	bridge, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close()
	var reachable atomic.Bool
	go func() {
		for {
			conn, err := bridge.Accept()
			if err != nil {
				return
			}
			if reachable.Load() {
				_, _ = conn.Write([]byte{0})
			}
			_ = conn.Close()
		}
	}()
	node, starts := fakeHelper(t, strings.NewReplacer("127.0.0.1:1", bridge.Addr().String(),
		`"peers":[]`, `"peers":[{"name":"dd-remote-phone","ip":"10.126.126.2","online":true}]`).Replace(fakeHelperUp))
	if err := node.Configure(EasyTierConfig{NetworkName: "net", NetworkSecret: "secret"}); err != nil {
		t.Fatal(err)
	}
	listed := func() bool {
		node.hub.mu.Lock()
		defer node.hub.mu.Unlock()
		return node.IsRunning() && len(node.hub.easytierPhones) == 1
	}
	eventually(t, 3*time.Second, "the device to be listed", listed)
	reachable.Store(true)
	node.NetworkChanged(context.Background())
	if got := starts(); got != 1 {
		t.Fatalf("a working connection was interrupted: %d starts", got)
	}
	reachable.Store(false)
	node.NetworkChanged(context.Background())
	eventually(t, 3*time.Second, "the helper to come up again", listed)
	if got := starts(); got != 2 {
		t.Fatalf("got %d starts after losing the device, want 2", got)
	}
}

func TestEasyTierNoRestartAfterDisconnectOrStop(t *testing.T) {
	for name, end := range map[string]func(*easyTierNode){
		"disconnect": func(n *easyTierNode) { _ = n.Disconnect() },
		"stop":       (*easyTierNode).Stop,
	} {
		t.Run(name, func(t *testing.T) {
			t.Parallel()
			node, starts := fakeHelper(t, "exit 1\n")
			_ = node.Configure(EasyTierConfig{NetworkName: "net", NetworkSecret: "secret"})
			end(node)
			want := starts()
			time.Sleep(easyTierRetryMin + 500*time.Millisecond)
			node.Refresh(context.Background())
			if got := starts(); got != want {
				t.Fatalf("helper started %d more times", got-want)
			}
		})
	}
}

func TestEasyTierConcurrentConfigureLeavesNoOrphans(t *testing.T) {
	ended := filepath.Join(t.TempDir(), "ended")
	node, starts := fakeHelper(t, `read init
while read line; do case "$line" in *stop*) break;; esac; done
echo e >> '`+ended+`'
`)
	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Go(func() { _ = node.Configure(EasyTierConfig{NetworkName: "net", NetworkSecret: "secret"}) })
	}
	wg.Wait()
	node.Stop()
	data, _ := os.ReadFile(ended)
	if got, want := bytes.Count(data, []byte("\n")), starts(); got != want || want != 8 {
		t.Fatalf("%d of %d helpers ended", got, want)
	}
}

// Networks saved with the old default nodes move to the current ones; a list the owner edited stays as it is.
func TestEasyTierDefaultNodesMoveOn(t *testing.T) {
	own := append(slices.Clone(previousEasyTierPeers), "tcp://192.0.2.1:11010")
	for _, c := range []struct{ saved, want []string }{
		{nil, defaultEasyTierPeers},
		{previousEasyTierPeers, defaultEasyTierPeers},
		{[]string{strings.Join(previousEasyTierPeers, ",")}, defaultEasyTierPeers}, // As an invitation carries them.
		{previousEasyTierPeers[:2], previousEasyTierPeers[:2]},
		{own, own},
	} {
		if got := normalizeEasyTierConfig(EasyTierConfig{Peers: c.saved}).Peers; !slices.Equal(got, c.want) {
			t.Errorf("%v became %v", c.saved, got)
		}
	}
}

func TestEasyTierRetiresPublicSecret(t *testing.T) {
	node, starts := fakeHelper(t, fakeHelperUp)
	if err := node.Configure(EasyTierConfig{NetworkName: "any", NetworkSecret: " " + publicEasyTierSecret + " "}); !errors.Is(err, errPublicEasyTierSecret) {
		t.Fatalf("Configure accepted the public secret: %v", err)
	}
	if easyTierConfigStatus(errPublicEasyTierSecret) != http.StatusGone {
		t.Fatal("the pages cannot tell the public secret apart")
	}

	// What 0.4.1-easytier saved on every device that kept the defaults.
	node.record = sealedEasyTierRecord{
		Config:       EasyTierConfig{NetworkName: publicEasyTierSecret, NetworkSecret: publicEasyTierSecret, Peers: defaultEasyTierPeers},
		KnownPeerIPs: []string{"10.126.126.2"},
	}
	if err := node.saveRecordLocked(); err != nil {
		t.Fatal(err)
	}
	reload := func() *easyTierNode {
		n, err := newEasyTierNode(node.dir, node.helperPath, node.hostname, make([]byte, 32), newHub("test"))
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(n.Stop)
		return n
	}
	for range 2 { // The notice survives a restart.
		next := reload()
		next.Start()
		if next.IsConfigured() || next.OwnsIP(netip.MustParseAddr("10.126.126.2")) || starts() != 0 {
			t.Fatal("still on the public network")
		}
		if state := next.hub.easytierState; state["state"] != "unconfigured" || state["notice"] != "public_secret_retired" {
			t.Fatalf("unexpected state: %v", state)
		}
	}
	next := reload()
	if err := next.Configure(EasyTierConfig{NetworkName: "mine", NetworkSecret: "private"}); err != nil {
		t.Fatal(err)
	}
	eventually(t, 3*time.Second, "the new network", next.IsRunning)
	if reload().record.PublicSecretRetired {
		t.Fatal("the notice outlived the new network")
	}
}

// Tailscale and EasyTier run side by side: neither may overwrite the other's state or devices.
func TestEasyTierStateIsSeparateFromTailnet(t *testing.T) {
	node, _ := fakeHelper(t, `read init
echo '{"type":"up","ips":["10.126.126.5"],"dialAddr":"127.0.0.1:1","online":true,"peers":[{"ip":"10.126.126.2","name":"dd-remote-mesh","online":true,"route":"relay"}]}'
while read line; do case "$line" in *stop*) exit 0;; esac; done
`)
	h := node.hub
	h.setTailnet(map[string]string{"state": "running", "account": "someone"}, []phone{{Name: "dd-remote-tail", IP: "100.64.0.9", Online: true, Route: "direct", TailnetPeer: true}})
	if err := node.Configure(EasyTierConfig{NetworkName: "net", NetworkSecret: "secret"}); err != nil {
		t.Fatal(err)
	}
	eventually(t, 5*time.Second, "the mesh", node.IsRunning)
	var snapshot struct {
		State    map[string]string `json:"state"`
		EasyTier map[string]string `json:"easytier"`
		Phones   []phone           `json:"phones"`
	}
	read := func() map[string]string {
		t.Helper()
		if err := json.Unmarshal(h.snapshot(), &snapshot); err != nil {
			t.Fatal(err)
		}
		routes := map[string]string{}
		for _, p := range snapshot.Phones {
			routes[p.IP] = p.Route
		}
		return routes
	}
	eventually(t, 5*time.Second, "both devices", func() bool { return len(read()) == 2 })
	if routes := read(); routes["100.64.0.9"] != "direct" || routes["10.126.126.2"] != "easytierRelay" {
		t.Fatalf("unexpected routes: %v", routes)
	}
	if snapshot.State["account"] != "someone" || snapshot.EasyTier["networkName"] != "net" {
		t.Fatalf("states mixed up: %v / %v", snapshot.State, snapshot.EasyTier)
	}
	if err := node.Disconnect(); err != nil {
		t.Fatal(err)
	}
	if routes := read(); len(routes) != 1 || snapshot.State["state"] != "running" || snapshot.EasyTier["state"] != "unconfigured" {
		t.Fatalf("leaving EasyTier changed Tailscale: %v %v", routes, snapshot.State)
	}
}

// A paired phone can answer before discovery lists it; its request for help must still reach the page.
func TestAssistOfferFromUnlistedPhone(t *testing.T) {
	const checked, seen, offline = "192.168.1.5", "192.168.1.6", "192.168.1.7"
	h := newHub("test")
	for _, ip := range []string{checked, seen, offline} {
		h.assistOffers[ip] = &assistOffer{ID: "offer-" + ip}
	}
	h.presence[checked], h.presence[seen] = time.Now().Add(time.Minute), time.Now().Add(time.Minute)
	h.presenceChecking[checked], h.presenceChecking[offline] = true, true
	var snapshot struct {
		Phones []phone `json:"phones"`
	}
	if err := json.Unmarshal(h.snapshot(), &snapshot); err != nil {
		t.Fatal(err)
	}
	offers := map[string]string{}
	for _, p := range snapshot.Phones {
		if p.AssistOffer != nil {
			offers[p.IP] = p.AssistOffer.ID
		}
	}
	if len(snapshot.Phones) != 3 || len(offers) != 2 || offers[checked] != "offer-"+checked || offers[seen] != "offer-"+seen {
		t.Fatalf("phones %v, offers %v", snapshot.Phones, offers)
	}
}

func TestEasyTierWithoutHelper(t *testing.T) {
	node, err := newEasyTierNode(t.TempDir(), "/nonexistent/helper", "dd-remote-ctl-test", make([]byte, 32), newHub("test"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(node.Stop)
	node.Start()
	if got := node.hub.easytierState["state"]; got != "unavailable" {
		t.Fatalf("a build without the helper reports %q", got)
	}
}

func freeTCPPort(t *testing.T) int {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := ln.Addr().(*net.TCPAddr).Port
	_ = ln.Close()
	return port
}

func TestEasyTierEndToEndDataPlane(t *testing.T) {
	helperBin, err := filepath.Abs(filepath.Join("..", "..", "build", "easytier", "ddremote-easytier"))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(helperBin); err != nil {
		t.Fatalf("desktop helper binary missing at %s: %v", helperBin, err)
	}

	var hostSecret [32]byte
	if _, err := rand.Read(hostSecret[:]); err != nil {
		t.Fatal(err)
	}

	// Start a localhost echo server acting as the Android host's 127.0.0.1:47820 HTTP/TLS listener.
	echoLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer echoLn.Close()
	echoAddr := echoLn.Addr().String()

	type headerResult struct {
		peer netip.Addr
		err  error
	}
	headerCh := make(chan headerResult, 4)
	go func() {
		for {
			c, err := echoLn.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				var hdr [48]byte
				if _, err := io.ReadFull(conn, hdr[:]); err != nil {
					headerCh <- headerResult{err: err}
					return
				}
				if !bytes.Equal(hdr[:32], hostSecret[:]) {
					headerCh <- headerResult{err: fmt.Errorf("bridge secret mismatch")}
					return
				}
				peerIP := netip.AddrFrom16([16]byte(hdr[32:48])).Unmap()
				headerCh <- headerResult{peer: peerIP}
				_, _ = io.Copy(conn, conn)
			}(c)
		}
	}()

	localIP := ""
	if ifaces, err := net.Interfaces(); err == nil {
		for _, iface := range ifaces {
			if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
				continue
			}
			addrs, err := iface.Addrs()
			if err != nil {
				continue
			}
			for _, a := range addrs {
				if ipNet, ok := a.(*net.IPNet); ok {
					if v4 := ipNet.IP.To4(); v4 != nil && !v4.IsLoopback() {
						localIP = v4.String()
						break
					}
				}
			}
			if localIP != "" {
				break
			}
		}
	}
	if localIP == "" {
		t.Skip("no non-loopback IPv4 interface available for EasyTier local peer test")
	}

	listenPort := freeTCPPort(t)
	hostListenURI := fmt.Sprintf("tcp://0.0.0.0:%d", listenPort)
	peerDialURI := fmt.Sprintf("tcp://%s:%d", localIP, listenPort)

	ctx, cancel := context.WithTimeout(context.Background(), 35*time.Second)
	defer cancel()

	hostCmd := exec.CommandContext(ctx, helperBin,
		"--mode", "host",
		"--hostname", "dd-remote-e2e-phone",
		"--forward", echoAddr,
		"--port", "47820",
		"--listen", hostListenURI,
	)
	hostStdin, err := hostCmd.StdinPipe()
	if err != nil {
		t.Fatal(err)
	}
	hostStdout, err := hostCmd.StdoutPipe()
	if err != nil {
		t.Fatal(err)
	}
	if err := hostCmd.Start(); err != nil {
		t.Fatalf("start host helper: %v", err)
	}
	defer func() {
		_, _ = io.WriteString(hostStdin, "{\"cmd\":\"stop\"}\n")
		_ = hostStdin.Close()
		_ = hostCmd.Wait()
	}()

	meshName := "dd-e2e-" + hex.EncodeToString(hostSecret[:4])
	meshSecret := hex.EncodeToString(hostSecret[:8])

	initHost, _ := json.Marshal(map[string]any{
		"cmd":           "init",
		"secret":        hex.EncodeToString(hostSecret[:]),
		"networkName":   meshName,
		"networkSecret": meshSecret,
		"peers":         []string{},
		"ipv4":          "10.177.88.2/24",
	})
	if _, err := hostStdin.Write(append(initHost, '\n')); err != nil {
		t.Fatal(err)
	}

	hostUp := make(chan error, 1)
	go func() {
		sc := bufio.NewScanner(hostStdout)
		for sc.Scan() {
			var ev helperEvent
			if json.Unmarshal(sc.Bytes(), &ev) == nil {
				if ev.Type == "up" {
					hostUp <- nil
					return
				}
				if ev.Type == "error" {
					hostUp <- fmt.Errorf("host error: %s", ev.Message)
					return
				}
			}
		}
		hostUp <- fmt.Errorf("host exited before up")
	}()

	select {
	case err := <-hostUp:
		if err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatal("timed out waiting for host EasyTier helper")
	}

	// Now start controller easyTierNode pointing directly at the localhost host peer.
	var ctlKey [32]byte
	_, _ = rand.Read(ctlKey[:])
	h := newHub("test")
	node, err := newEasyTierNode(t.TempDir(), helperBin, "dd-remote-ctl-e2e", ctlKey[:], h)
	if err != nil {
		t.Fatal(err)
	}
	defer node.Stop()

	if err := node.Configure(EasyTierConfig{
		NetworkName:   meshName,
		NetworkSecret: meshSecret,
		Peers:         []string{peerDialURI},
		IPv4:          "10.177.88.3/24",
	}); err != nil {
		t.Fatalf("controller Configure failed: %v", err)
	}

	if err := node.WaitReady(ctx, "10.177.88.2"); err != nil {
		t.Fatalf("controller WaitReady failed: %v", err)
	}
	if !node.OwnsIP(netip.MustParseAddr("10.177.88.2")) {
		t.Fatal("expected controller OwnsIP(10.177.88.2) to be true")
	}

	conn, err := node.DialContext(ctx, "tcp", "10.177.88.2:47820")
	if err != nil {
		t.Fatalf("DialContext through EasyTier mesh failed: %v", err)
	}
	defer conn.Close()

	payload := []byte("hello-easytier-userspace-dataplane\n")
	if _, err := conn.Write(payload); err != nil {
		t.Fatalf("write payload failed: %v", err)
	}
	buf := make([]byte, len(payload))
	if _, err := io.ReadFull(conn, buf); err != nil {
		t.Fatalf("read echoed payload failed: %v", err)
	}
	if !bytes.Equal(buf, payload) {
		t.Fatalf("echo mismatch: got %q, want %q", buf, payload)
	}

	select {
	case res := <-headerCh:
		if res.err != nil {
			t.Fatalf("host bridge header error: %v", res.err)
		}
		if res.peer.String() != "10.177.88.3" {
			t.Fatalf("host saw peer IP %s, want 10.177.88.3", res.peer)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("timed out waiting for host bridge header validation")
	}

	// Joining the network gives access to DD-Remote only, never to other services on the Android device.
	private, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer private.Close()
	reached := make(chan struct{}, 1)
	go func() {
		if c, err := private.Accept(); err == nil {
			_ = c.Close()
			reached <- struct{}{}
		}
	}()
	tryCtx, stopTry := context.WithTimeout(ctx, 4*time.Second)
	defer stopTry()
	target := fmt.Sprintf("10.177.88.2:%d", private.Addr().(*net.TCPAddr).Port)
	if other, err := node.DialContext(tryCtx, "tcp", target); err == nil {
		_ = other.Close()
		t.Error("a network member opened a connection to another port")
	}
	select {
	case <-reached:
		t.Error("a network member reached a private service on the Android device")
	case <-time.After(500 * time.Millisecond):
	}
}
