// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package core

import (
	"bufio"
	"context"
	"crypto/rand"
	"encoding/binary"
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
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	easyTierFileName = "easytier.sealed"
	easyTierBoxLabel = "easytier-config"

	// A helper that exits is started again after a delay that doubles from easyTierRetryMin to easyTierRetryMax.
	// One that ran for easyTierStableRun starts over from the shortest delay.
	easyTierRetryMin  = 2 * time.Second
	easyTierRetryMax  = time.Minute
	easyTierStableRun = time.Minute

	// publicEasyTierSecret was the default secret of every 0.4.1-easytier install, so anyone can join a network
	// that uses it and reach this device. It is never used to connect again.
	publicEasyTierSecret = "DD-Remote_EasyTier"
)

var errPublicEasyTierSecret = errors.New("this network secret is public; use the one shown on the Android device")

var defaultEasyTierPeers = []string{
	"tcp://183.230.36.171:11010",
	"tcp://et1.fuis.top:11010",
	"tcp://easytier.weiai.org.cn:11010",
	"wss://bja-etpbc.teleseon.cn",
}

// EasyTierConfig holds the owner's EasyTier virtual network settings.
type EasyTierConfig struct {
	NetworkName   string   `json:"networkName"`
	NetworkSecret string   `json:"networkSecret"`
	Peers         []string `json:"peers,omitempty"`
	IPv4          string   `json:"ipv4,omitempty"`
}

type sealedEasyTierRecord struct {
	Config       EasyTierConfig `json:"config"`
	LastIP       string         `json:"lastIp,omitempty"`
	KnownPeerIPs []string       `json:"knownPeerIps,omitempty"`
	// PublicSecretRetired tells the owner why this device left its network, until they set up a new one.
	PublicSecretRetired bool `json:"publicSecretRetired,omitempty"`
}

type helperInitCmd struct {
	Cmd           string   `json:"cmd"`
	Secret        string   `json:"secret"`
	NetworkName   string   `json:"networkName"`
	NetworkSecret string   `json:"networkSecret"`
	Peers         []string `json:"peers"`
	IPv4          string   `json:"ipv4,omitempty"`
}

type helperPeer struct {
	Name   string `json:"name"`
	IP     string `json:"ip"`
	Online bool   `json:"online"`
	Route  string `json:"route"`
}

type helperEvent struct {
	Type        string       `json:"type"`
	Message     string       `json:"message"`
	IPs         []string     `json:"ips"`
	Hostname    string       `json:"hostname"`
	NetworkName string       `json:"networkName"`
	DialAddr    string       `json:"dialAddr"`
	Online      bool         `json:"online"`
	Peers       []helperPeer `json:"peers"`
}

// easyTierNode supervises the userspace easytier-helper child process and exposes DialContext.
type easyTierNode struct {
	dir        string
	helperPath string
	hostname   string
	box        *sealBox
	hub        *hub

	// opMu serializes starting and stopping the helper, so at most one runs. Take it before mu, never after.
	opMu sync.Mutex

	mu         sync.Mutex
	closed     bool
	record     sealedEasyTierRecord
	running    bool
	dialAddr   string
	secret     [32]byte
	selfIP     netip.Addr
	peerIPs    map[string]bool
	cmd        *exec.Cmd
	stdin      io.WriteCloser
	procDone   chan struct{} // Closed once the last started helper is reaped and its state is published.
	waiters    []chan struct{}
	lastErr    string
	retry      *time.Timer
	retryDelay time.Duration
}

func newEasyTierNode(dir, helperPath, hostname string, key []byte, h *hub) (*easyTierNode, error) {
	box, err := newSealBox(key, easyTierBoxLabel)
	if err != nil {
		return nil, err
	}
	n := &easyTierNode{
		dir:        dir,
		helperPath: strings.TrimSpace(helperPath),
		hostname:   hostname,
		box:        box,
		hub:        h,
		peerIPs:    map[string]bool{},
	}
	n.loadRecordLocked()
	return n, nil
}

func (n *easyTierNode) recordPath() string {
	return filepath.Join(n.dir, easyTierFileName)
}

func (n *easyTierNode) loadRecordLocked() {
	data, err := os.ReadFile(n.recordPath())
	if err != nil {
		return
	}
	plain, err := n.box.open(data)
	if err != nil {
		return
	}
	defer clear(plain)
	var rec sealedEasyTierRecord
	if json.Unmarshal(plain, &rec) == nil {
		if strings.TrimSpace(rec.Config.NetworkSecret) == publicEasyTierSecret {
			n.record = sealedEasyTierRecord{PublicSecretRetired: true}
			_ = n.saveRecordLocked()
			return
		}
		n.record = normalizeEasyTierRecord(rec)
		if addr, err := netip.ParseAddr(n.record.LastIP); err == nil && addr.Is4() {
			n.selfIP = addr
		}
		for _, ip := range n.record.KnownPeerIPs {
			n.peerIPs[ip] = true
		}
	}
}

func (n *easyTierNode) saveRecordLocked() error {
	plain, err := json.Marshal(n.record)
	if err != nil {
		return err
	}
	sealed := n.box.seal(plain)
	clear(plain)
	return writeFileAtomic(n.recordPath(), sealed, 0o600)
}

func normalizeEasyTierConfig(cfg EasyTierConfig) EasyTierConfig {
	cfg.NetworkName = strings.TrimSpace(cfg.NetworkName)
	cfg.NetworkSecret = strings.TrimSpace(cfg.NetworkSecret)
	cfg.IPv4 = strings.TrimSpace(cfg.IPv4)
	cleaned := make([]string, 0, len(cfg.Peers))
	seen := map[string]bool{}
	for _, p := range cfg.Peers {
		for _, part := range strings.Split(p, ",") {
			u := strings.TrimSpace(part)
			lower := strings.ToLower(u)
			if lower == "tcp://public.easytier.cn:11010" || lower == "tcp://public.easytier.top:11010" {
				continue
			}
			if u != "" && !seen[u] {
				seen[u] = true
				cleaned = append(cleaned, u)
			}
		}
	}
	if len(cleaned) == 0 {
		cleaned = slices.Clone(defaultEasyTierPeers)
	}
	cfg.Peers = cleaned
	return cfg
}

func normalizeEasyTierRecord(rec sealedEasyTierRecord) sealedEasyTierRecord {
	rec.Config = normalizeEasyTierConfig(rec.Config)
	if rec.Config.NetworkName == "" {
		rec.Config.Peers = nil
	}
	return rec
}

func (c EasyTierConfig) configured() bool {
	return c.NetworkName != "" && c.NetworkSecret != ""
}

func (n *easyTierNode) Start() {
	n.mu.Lock()
	closed, cfg, retired := n.closed, n.record.Config, n.record.PublicSecretRetired
	n.mu.Unlock()
	if closed {
		return
	}
	if !cfg.configured() {
		state := map[string]string{"state": "unconfigured"}
		if retired {
			state["notice"] = "public_secret_retired"
		}
		n.hub.setTailnet(state, []phone{})
		return
	}
	n.restart()
}

func (n *easyTierNode) Stop() {
	n.mu.Lock()
	n.closed = true
	n.notifyWaitersLocked()
	n.mu.Unlock()
	n.opMu.Lock()
	defer n.opMu.Unlock()
	n.stopHelper()
}

func (n *easyTierNode) Configure(cfg EasyTierConfig) error {
	n.opMu.Lock()
	defer n.opMu.Unlock()
	n.mu.Lock()
	if n.closed {
		n.mu.Unlock()
		return errors.New("core is stopping")
	}
	prev := n.record.Config
	cfg = normalizeEasyTierConfig(cfg)
	if cfg.NetworkName == "" {
		n.mu.Unlock()
		return errors.New("network name is required")
	}
	if cfg.NetworkSecret == "" {
		if prev.NetworkName == cfg.NetworkName && prev.NetworkSecret != "" {
			cfg.NetworkSecret = prev.NetworkSecret
		} else {
			n.mu.Unlock()
			return errors.New("network secret is required")
		}
	}
	if cfg.NetworkSecret == publicEasyTierSecret {
		n.mu.Unlock()
		return errPublicEasyTierSecret
	}
	n.record.Config = cfg
	n.record.PublicSecretRetired = false
	n.lastErr = ""
	n.retryDelay = 0
	if err := n.saveRecordLocked(); err != nil {
		n.mu.Unlock()
		return err
	}
	n.mu.Unlock()

	n.stopHelper()
	return n.startHelper(cfg)
}

// easyTierConfigStatus lets the pages tell the retired public secret apart from a malformed configuration.
func easyTierConfigStatus(err error) int {
	if errors.Is(err, errPublicEasyTierSecret) {
		return http.StatusGone
	}
	return http.StatusBadRequest
}

func (n *easyTierNode) Disconnect() error {
	n.opMu.Lock()
	defer n.opMu.Unlock()
	n.mu.Lock()
	n.record = sealedEasyTierRecord{}
	n.dialAddr = ""
	n.running = false
	n.selfIP = netip.Addr{}
	n.peerIPs = map[string]bool{}
	n.lastErr = ""
	n.notifyWaitersLocked()
	n.mu.Unlock()

	n.stopHelper()
	_ = os.Remove(n.recordPath())
	n.hub.setTailnet(map[string]string{"state": "unconfigured"}, []phone{})
	return nil
}

// Refresh asks a running helper for its peers, and starts a configured one that has stopped without waiting
// for its next retry.
func (n *easyTierNode) Refresh(ctx context.Context) {
	n.mu.Lock()
	stdin := n.stdin
	running := n.running
	stopped := n.cmd == nil
	n.mu.Unlock()
	if stopped {
		n.restart()
		return
	}
	if stdin != nil && running {
		_, _ = io.WriteString(stdin, "{\"cmd\":\"refresh\"}\n")
		wait := 500 * time.Millisecond
		select {
		case <-ctx.Done():
		case <-time.After(wait):
		}
	}
}

// restart starts the helper if one should be running and none is.
func (n *easyTierNode) restart() {
	n.opMu.Lock()
	defer n.opMu.Unlock()
	n.mu.Lock()
	cfg := n.record.Config
	idle := !n.closed && n.cmd == nil && cfg.configured()
	n.mu.Unlock()
	if !idle {
		return
	}
	n.stopHelper() // Clears a pending retry and lets the exited helper publish its last state first.
	_ = n.startHelper(cfg)
}

func (n *easyTierNode) scheduleRetryLocked(ran time.Duration) {
	if n.closed || !n.record.Config.configured() {
		return
	}
	if n.retryDelay == 0 || ran >= easyTierStableRun {
		n.retryDelay = easyTierRetryMin
	} else {
		n.retryDelay = min(n.retryDelay*2, easyTierRetryMax)
	}
	if n.retry != nil {
		n.retry.Stop()
	}
	n.retry = time.AfterFunc(n.retryDelay, n.restart)
}

func (n *easyTierNode) WaitReady(ctx context.Context, targetIP string) error {
	targetIP = strings.TrimSpace(targetIP)
	for {
		n.mu.Lock()
		if n.closed {
			n.mu.Unlock()
			return errors.New("core stopped")
		}
		ready := n.running && n.dialAddr != ""
		hasTarget := targetIP == "" || n.peerIPs[targetIP]
		errMsg := n.lastErr
		ch := make(chan struct{})
		n.waiters = append(n.waiters, ch)
		n.mu.Unlock()

		if ready && hasTarget {
			return nil
		}
		if errMsg != "" && !ready {
			return errors.New(errMsg)
		}
		select {
		case <-ctx.Done():
			if ready {
				return nil
			}
			return ctx.Err()
		case <-ch:
		}
	}
}

func (n *easyTierNode) notifyWaitersLocked() {
	for _, ch := range n.waiters {
		close(ch)
	}
	n.waiters = nil
}

func (n *easyTierNode) ConfigSummary() map[string]any {
	n.mu.Lock()
	defer n.mu.Unlock()
	cfg := n.record.Config
	peers := slices.Clone(cfg.Peers)
	if len(peers) == 0 {
		peers = slices.Clone(defaultEasyTierPeers)
	}
	return map[string]any{
		"configured":  cfg.configured(),
		"networkName": cfg.NetworkName,
		"peers":       peers,
		"ipv4":        cfg.IPv4,
		"hasSecret":   cfg.NetworkSecret != "",
	}
}

func (n *easyTierNode) IsConfigured() bool {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.record.Config.configured()
}

func (n *easyTierNode) IsRunning() bool {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.running && n.dialAddr != ""
}

func (n *easyTierNode) RememberPeerIP(ip string) {
	addr, err := netip.ParseAddr(strings.TrimSpace(ip))
	if err != nil || !addr.Is4() || addr.Zone() != "" {
		return
	}
	norm := addr.String()
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.peerIPs[norm] {
		return
	}
	n.peerIPs[norm] = true
	if !slices.Contains(n.record.KnownPeerIPs, norm) {
		n.record.KnownPeerIPs = append(n.record.KnownPeerIPs, norm)
		_ = n.saveRecordLocked()
	}
}

func (n *easyTierNode) OwnsIP(addr netip.Addr) bool {
	if !addr.IsValid() || !addr.Is4() || addr.Zone() != "" {
		return false
	}
	norm := addr.String()
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.peerIPs[norm] {
		return true
	}
	if n.selfIP.IsValid() {
		if n.selfIP == addr {
			return true
		}
		s := n.selfIP.As4()
		a := addr.As4()
		if s[0] == a[0] && s[1] == a[1] && s[2] == a[2] {
			return true
		}
	}
	return false
}

func (n *easyTierNode) DialContext(ctx context.Context, network, address string) (net.Conn, error) {
	if !strings.HasPrefix(network, "tcp") {
		return nil, fmt.Errorf("unsupported EasyTier network %q", network)
	}
	n.mu.Lock()
	dialAddr := n.dialAddr
	secret := n.secret
	n.mu.Unlock()
	if dialAddr == "" {
		return nil, errors.New("EasyTier is not connected")
	}
	if len(address) == 0 || len(address) > 64 {
		return nil, errors.New("invalid EasyTier target address")
	}
	d := net.Dialer{Timeout: 8 * time.Second}
	conn, err := d.DialContext(ctx, "tcp", dialAddr)
	if err != nil {
		return nil, err
	}
	if dl, ok := ctx.Deadline(); ok {
		_ = conn.SetDeadline(dl)
	} else {
		_ = conn.SetDeadline(time.Now().Add(12 * time.Second))
	}
	pkt := make([]byte, 34+len(address))
	copy(pkt[:32], secret[:])
	binary.BigEndian.PutUint16(pkt[32:34], uint16(len(address)))
	copy(pkt[34:], address)
	if _, err := conn.Write(pkt); err != nil {
		_ = conn.Close()
		return nil, err
	}
	var status [1]byte
	if _, err := io.ReadFull(conn, status[:]); err != nil {
		_ = conn.Close()
		return nil, err
	}
	if status[0] != 0x00 {
		br := bufio.NewReader(io.LimitReader(conn, 512))
		msg, _ := br.ReadString('\n')
		_ = conn.Close()
		msg = strings.TrimSpace(msg)
		if msg == "" {
			msg = "EasyTier dial failed"
		}
		return nil, errors.New(msg)
	}
	_ = conn.SetDeadline(time.Time{})
	return conn, nil
}

func (n *easyTierNode) resolveHelperBinary() (string, error) {
	if n.helperPath != "" {
		if info, err := os.Stat(n.helperPath); err == nil && !info.IsDir() {
			return n.helperPath, nil
		}
		return "", fmt.Errorf("EasyTier helper not found at %s", n.helperPath)
	}
	name := "ddremote-easytier"
	if runtime.GOOS == "windows" {
		name = "ddremote-easytier.exe"
	}
	if exe, err := os.Executable(); err == nil {
		candidate := filepath.Join(filepath.Dir(exe), name)
		if info, err := os.Stat(candidate); err == nil && !info.IsDir() {
			return candidate, nil
		}
	}
	if cwd, err := os.Getwd(); err == nil {
		for _, rel := range []string{
			filepath.Join(cwd, name),
			filepath.Join(cwd, "build", "easytier", name),
			filepath.Join(cwd, "..", "..", "build", "easytier", name),
		} {
			if info, err := os.Stat(rel); err == nil && !info.IsDir() {
				return rel, nil
			}
		}
	}
	if p, err := exec.LookPath(name); err == nil {
		return p, nil
	}
	return "", fmt.Errorf("%s binary not found", name)
}

// stopHelper returns once no helper runs. The caller holds opMu.
func (n *easyTierNode) stopHelper() {
	n.mu.Lock()
	cmd := n.cmd
	stdin := n.stdin
	done := n.procDone
	n.cmd = nil
	n.stdin = nil
	n.procDone = nil
	n.running = false
	n.dialAddr = ""
	if n.retry != nil {
		n.retry.Stop()
		n.retry = nil
	}
	n.mu.Unlock()

	if stdin != nil {
		_, _ = io.WriteString(stdin, "{\"cmd\":\"stop\"}\n")
		_ = stdin.Close()
	}
	if done == nil {
		return
	}
	if cmd != nil {
		select {
		case <-done:
			return
		case <-time.After(1500 * time.Millisecond):
			_ = cmd.Process.Kill()
		}
	}
	<-done
}

// startFailed publishes why the helper could not be started. The caller holds opMu.
func (n *easyTierNode) startFailed(cfg EasyTierConfig, err error, retry bool) error {
	n.mu.Lock()
	n.lastErr = err.Error()
	if retry {
		n.scheduleRetryLocked(0)
	}
	n.notifyWaitersLocked()
	n.mu.Unlock()
	n.hub.setTailnet(map[string]string{
		"state":       "error",
		"message":     err.Error(),
		"networkName": cfg.NetworkName,
	}, []phone{})
	return err
}

// startHelper launches the helper. The caller holds opMu and has stopped the previous one.
func (n *easyTierNode) startHelper(cfg EasyTierConfig) error {
	bin, err := n.resolveHelperBinary()
	if err != nil {
		return n.startFailed(cfg, err, false)
	}

	var secret [32]byte
	if _, err := rand.Read(secret[:]); err != nil {
		return n.startFailed(cfg, err, true)
	}
	line, err := json.Marshal(helperInitCmd{
		Cmd:           "init",
		Secret:        hex.EncodeToString(secret[:]),
		NetworkName:   cfg.NetworkName,
		NetworkSecret: cfg.NetworkSecret,
		Peers:         cfg.Peers,
		IPv4:          cfg.IPv4,
	})
	if err != nil {
		return n.startFailed(cfg, err, false)
	}

	n.hub.setTailnet(map[string]string{
		"state":       "starting",
		"networkName": cfg.NetworkName,
	}, []phone{})

	cmd := exec.Command(bin, "--mode", "controller", "--hostname", n.hostname)
	stdin, err := cmd.StdinPipe()
	if err != nil {
		return n.startFailed(cfg, err, true)
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		_ = stdin.Close()
		return n.startFailed(cfg, err, true)
	}
	if err := cmd.Start(); err != nil {
		_ = stdin.Close()
		return n.startFailed(cfg, err, true)
	}

	done := make(chan struct{})
	n.mu.Lock()
	n.cmd = cmd
	n.stdin = stdin
	n.procDone = done
	n.secret = secret
	n.running = false
	n.dialAddr = ""
	n.lastErr = ""
	n.mu.Unlock()
	// The reader also reaps the process, so it must run before anything here can wait for the helper to exit.
	go n.readLoop(cmd, stdout, done, cfg.NetworkName, time.Now())

	if _, err := stdin.Write(append(line, '\n')); err != nil {
		n.stopHelper()
		return n.startFailed(cfg, err, true)
	}
	return nil
}

func (n *easyTierNode) readLoop(cmd *exec.Cmd, stdout io.ReadCloser, done chan struct{}, networkName string, started time.Time) {
	defer close(done)
	scanner := bufio.NewScanner(stdout)
	scanner.Buffer(make([]byte, 0, 64*1024), 1024*1024)
	sawError := false
	for scanner.Scan() {
		text := strings.TrimSpace(scanner.Text())
		if text == "" {
			continue
		}
		var ev helperEvent
		if json.Unmarshal([]byte(text), &ev) != nil {
			continue
		}
		switch ev.Type {
		case "up", "status":
			n.handleMeshEvent(cmd, ev, networkName)
		case "error":
			sawError = true
			msg := strings.TrimSpace(ev.Message)
			if msg == "" {
				msg = "EasyTier failed"
			}
			n.mu.Lock()
			stillCurrent := n.cmd == cmd
			if stillCurrent {
				n.lastErr = msg
				n.running = false
				n.dialAddr = ""
				n.notifyWaitersLocked()
			}
			n.mu.Unlock()
			if stillCurrent {
				n.hub.setTailnet(map[string]string{
					"state":       "error",
					"message":     msg,
					"networkName": networkName,
				}, []phone{})
			}
		}
	}

	waitErr := cmd.Wait()
	n.mu.Lock()
	stillCurrent := n.cmd == cmd && !n.closed
	if n.cmd == cmd {
		n.cmd = nil
		n.stdin = nil
		n.running = false
		n.dialAddr = ""
		if stillCurrent {
			if !sawError && n.lastErr == "" {
				if waitErr != nil {
					n.lastErr = waitErr.Error()
				} else {
					n.lastErr = "EasyTier helper exited unexpectedly"
				}
			}
			n.scheduleRetryLocked(time.Since(started))
		}
		n.notifyWaitersLocked()
	}
	errMsg := n.lastErr
	n.mu.Unlock()

	if stillCurrent && !sawError {
		n.hub.setTailnet(map[string]string{
			"state":       "error",
			"message":     errMsg,
			"networkName": networkName,
		}, []phone{})
	}
}

func (n *easyTierNode) handleMeshEvent(cmd *exec.Cmd, ev helperEvent, fallbackNet string) {
	selfIPStr := ""
	var selfAddr netip.Addr
	for _, s := range ev.IPs {
		if a, err := netip.ParseAddr(strings.TrimSpace(s)); err == nil && a.Is4() {
			selfAddr = a
			selfIPStr = a.String()
			break
		}
	}
	netName := strings.TrimSpace(ev.NetworkName)
	if netName == "" {
		netName = fallbackNet
	}
	hostname := strings.TrimSpace(ev.Hostname)
	if hostname == "" {
		hostname = n.hostname
	}

	phones := make([]phone, 0, len(ev.Peers))
	n.mu.Lock()
	if n.cmd != cmd { // A helper being stopped can still have events queued.
		n.mu.Unlock()
		return
	}
	peerSet := make(map[string]bool, len(ev.Peers)+len(n.record.KnownPeerIPs))
	for _, known := range n.record.KnownPeerIPs {
		peerSet[known] = true
	}
	if ev.DialAddr != "" {
		n.dialAddr = ev.DialAddr
		n.running = true
	}
	if selfAddr.IsValid() {
		n.selfIP = selfAddr
		if n.record.LastIP != selfIPStr {
			n.record.LastIP = selfIPStr
			_ = n.saveRecordLocked()
		}
	}
	for _, peer := range ev.Peers {
		name := strings.TrimSpace(peer.Name)
		ip := strings.TrimSpace(peer.IP)
		if ip == "" {
			continue
		}
		peerSet[ip] = true
		if !strings.HasPrefix(strings.ToLower(name), "dd-remote-") || isController(name) {
			continue
		}
		route := strings.TrimSpace(peer.Route)
		if route == "" {
			route = "direct"
		}
		phones = append(phones, phone{
			Name:        name,
			IP:          ip,
			Online:      peer.Online,
			TailnetPeer: true,
			Route:       route,
		})
	}
	n.peerIPs = peerSet
	n.lastErr = ""
	n.notifyWaitersLocked()
	n.mu.Unlock()

	sort.Slice(phones, func(i, j int) bool { return phones[i].Name < phones[j].Name })
	state := map[string]string{
		"state":       "running",
		"self":        hostname,
		"networkName": netName,
		"online":      strconv.FormatBool(ev.Online),
	}
	if selfIPStr != "" {
		state["ip"] = selfIPStr
	}
	n.hub.setTailnet(state, phones)
}
