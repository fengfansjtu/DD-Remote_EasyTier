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
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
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
