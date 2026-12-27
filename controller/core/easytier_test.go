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
	"strings"
	"sync"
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
		LastIP:       "10.126.126.5",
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
		if next.hub.state["state"] != "unconfigured" || next.hub.state["notice"] != "public_secret_retired" {
			t.Fatalf("unexpected state: %v", next.hub.state)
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
}
