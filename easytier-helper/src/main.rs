// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

//! Userspace EasyTier mesh helper (`no_tun = true`, `smoltcp` data-plane).
//!
//! Runs as a child process of the DD-Remote host app (Android) or controller core (desktop / mobile),
//! reading line-delimited JSON commands on stdin and emitting line-delimited JSON events on stdout.
//! All secrets (`secret`, `networkName`, `networkSecret`, `peers`) are passed exclusively via the
//! initial `init` JSON line on stdin and never via argv.

use std::{
    collections::{BTreeMap, HashSet},
    net::{IpAddr, Ipv4Addr, SocketAddr},
    sync::Arc,
    time::Duration,
};

use anyhow::{Context, Result, anyhow, bail};
use clap::{Parser, ValueEnum};
use easytier::instance::factory::{NativeCoreInstance, create_native_instance};
use easytier_core::config::toml::TomlConfigLoader;
use serde::{Deserialize, Serialize};
use subtle::ConstantTimeEq;
use tokio::{
    io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader},
    net::{TcpListener, TcpStream},
    sync::{Notify, Semaphore},
    time,
};

const DEFAULT_PUBLIC_PEERS: &[&str] = &[
    // China: two that only help devices connect directly, then three that can also relay.
    "wss://bja-etpbc.teleseon.cn",
    "wss://et.w0m.top",
    "txt://net.qicwken.top",
    "txt://et.lctn.cc.cd",
    "tcp://easytier.weiai.org.cn:11010",
    // Overseas fallbacks that can relay.
    "ws://161.33.207.13:51011",
    "tcp://225284.xyz:11010",
];
const MAX_ACTIVE_CONNS: usize = 64;
const BRIDGE_TIMEOUT: Duration = Duration::from_secs(5);
const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);

#[derive(Debug, Clone, Copy, PartialEq, Eq, ValueEnum)]
enum Mode {
    Host,
    Controller,
}

#[derive(Debug, Parser)]
#[command(name = "easytier-helper", about = "Userspace EasyTier helper for DD-Remote")]
struct Args {
    #[arg(long, value_enum)]
    mode: Mode,
    #[arg(long, default_value = "dd-remote")]
    hostname: String,
    #[arg(long, default_value = "127.0.0.1:47820")]
    forward: String,
    #[arg(long, default_value_t = 47820)]
    port: u16,
    #[arg(long = "listen")]
    listeners: Vec<String>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct InitCmd {
    cmd: String,
    secret: String,
    network_name: String,
    network_secret: String,
    #[serde(default)]
    peers: Vec<String>,
    #[serde(default)]
    ipv4: String,
}

#[derive(Debug, Deserialize)]
struct GenericCmd {
    cmd: String,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
struct PeerInfo {
    name: String,
    ip: String,
    online: bool,
    route: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct MeshSnapshot {
    ips: Vec<String>,
    hostname: String,
    online: bool,
    peer_count: usize,
    peers: Vec<PeerInfo>,
}

static OUT_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

fn emit(value: serde_json::Value) {
    if let Ok(line) = serde_json::to_string(&value) {
        let _guard = OUT_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        println!("{line}");
    }
}

fn emit_error(msg: &str) {
    emit(serde_json::json!({
        "type": "error",
        "message": msg,
    }));
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn install_parent_death_signal() {
    // Ask the kernel to send SIGTERM if the parent process dies unexpectedly.
    unsafe {
        libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGTERM);
    }
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn install_parent_death_signal() {}

fn decode_secret(hex_str: &str) -> Result<[u8; 32]> {
    let bytes = hex::decode(hex_str.trim()).context("invalid bridge secret hex")?;
    if bytes.len() != 32 {
        bail!("bridge secret must be 32 bytes");
    }
    let mut out = [0u8; 32];
    out.copy_from_slice(&bytes);
    Ok(out)
}

/// Access rules for traffic other mesh members send to this node.
///
/// With `no_tun`, EasyTier passes traffic for this node's virtual IP to the same port on 127.0.0.1. It also
/// passes on packets the sender marks for an exit node, to any address this device can reach, even though
/// this node is not one. So only the port the host serves is open, and nothing is forwarded. Replies to
/// connections this node opened are let through by EasyTier itself.
fn access_rules(args: &Args) -> toml::Value {
    // Numbers from EasyTier's acl.proto.
    const INBOUND: i64 = 1;
    const FORWARD: i64 = 3;
    const ALLOW: i64 = 1;
    const DROP: i64 = 2;
    const TCP: i64 = 1;
    const ICMP: i64 = 3;

    let allow = |name: &str, protocol: i64, ports: Vec<String>| {
        let mut rule = toml::map::Map::new();
        rule.insert("name".into(), toml::Value::String(name.into()));
        rule.insert("enabled".into(), toml::Value::Boolean(true));
        rule.insert("priority".into(), toml::Value::Integer(1000));
        rule.insert("protocol".into(), toml::Value::Integer(protocol));
        rule.insert(
            "ports".into(),
            toml::Value::Array(ports.into_iter().map(toml::Value::String).collect()),
        );
        rule.insert("action".into(), toml::Value::Integer(ALLOW));
        toml::Value::Table(rule)
    };
    let drop_by_default = |name: &str, chain_type: i64, rules: Vec<toml::Value>| {
        let mut chain = toml::map::Map::new();
        chain.insert("name".into(), toml::Value::String(name.into()));
        chain.insert("enabled".into(), toml::Value::Boolean(true));
        chain.insert("chain_type".into(), toml::Value::Integer(chain_type));
        chain.insert("default_action".into(), toml::Value::Integer(DROP));
        chain.insert("rules".into(), toml::Value::Array(rules));
        toml::Value::Table(chain)
    };

    let mut inbound = vec![allow("ping", ICMP, vec![])];
    if args.mode == Mode::Host {
        inbound.push(allow("dd-remote", TCP, vec![args.port.to_string()]));
    }

    let mut acl_v1 = toml::map::Map::new();
    acl_v1.insert(
        "chains".into(),
        toml::Value::Array(vec![
            drop_by_default("inbound", INBOUND, inbound),
            drop_by_default("forward", FORWARD, vec![]),
        ]),
    );
    let mut acl = toml::map::Map::new();
    acl.insert("acl_v1".into(), toml::Value::Table(acl_v1));
    toml::Value::Table(acl)
}

fn build_toml_config(args: &Args, init: &InitCmd) -> Result<String> {
    let network_name = init.network_name.trim();
    if network_name.is_empty() {
        bail!("networkName is required");
    }
    let network_secret = init.network_secret.trim();
    if network_secret.is_empty() {
        bail!("networkSecret is required");
    }

    let listeners: Vec<String> = if args.listeners.is_empty() {
        vec![
            "udp://0.0.0.0:0".to_string(),
            "tcp://0.0.0.0:0".to_string(),
        ]
    } else {
        args.listeners
            .iter()
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .collect()
    };

    let mut peers: Vec<String> = init
        .peers
        .iter()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .collect();
    if peers.is_empty() && args.listeners.is_empty() {
        peers.extend(DEFAULT_PUBLIC_PEERS.iter().map(|s| (*s).to_string()));
    }

    let ipv4_trim = init.ipv4.trim();
    let dhcp = ipv4_trim.is_empty();
    let ipv4_val = if dhcp {
        String::new()
    } else if ipv4_trim.contains('/') {
        ipv4_trim.to_string()
    } else {
        format!("{ipv4_trim}/24")
    };

    let mut doc = toml::map::Map::new();
    doc.insert("instance_name".into(), toml::Value::String("dd-remote".into()));
    doc.insert("hostname".into(), toml::Value::String(args.hostname.clone()));
    doc.insert("dhcp".into(), toml::Value::Boolean(dhcp));
    if !dhcp {
        doc.insert("ipv4".into(), toml::Value::String(ipv4_val));
    }
    doc.insert(
        "listeners".into(),
        toml::Value::Array(listeners.into_iter().map(toml::Value::String).collect()),
    );

    doc.insert("acl".into(), access_rules(args));

    let mut net_id = toml::map::Map::new();
    net_id.insert("network_name".into(), toml::Value::String(network_name.to_string()));
    net_id.insert("network_secret".into(), toml::Value::String(network_secret.to_string()));
    doc.insert("network_identity".into(), toml::Value::Table(net_id));

    if !peers.is_empty() {
        let peer_tables = peers
            .into_iter()
            .map(|uri| {
                let mut t = toml::map::Map::new();
                t.insert("uri".into(), toml::Value::String(uri));
                toml::Value::Table(t)
            })
            .collect();
        doc.insert("peer".into(), toml::Value::Array(peer_tables));
    }

    let mut flags = toml::map::Map::new();
    flags.insert("no_tun".into(), toml::Value::Boolean(true));
    flags.insert("use_smoltcp".into(), toml::Value::Boolean(true));
    flags.insert("enable_encryption".into(), toml::Value::Boolean(true));
    flags.insert("disable_p2p".into(), toml::Value::Boolean(false));
    flags.insert("latency_first".into(), toml::Value::Boolean(true));
    // Neither side of DD-Remote tunnels TCP through KCP or QUIC, so do not accept it from other members.
    flags.insert("disable_kcp_input".into(), toml::Value::Boolean(true));
    flags.insert("disable_quic_input".into(), toml::Value::Boolean(true));
    doc.insert("flags".into(), toml::Value::Table(flags));

    toml::to_string(&toml::Value::Table(doc)).context("serialize EasyTier config")
}

async fn collect_snapshot(instance: &Arc<NativeCoreInstance>) -> MeshSnapshot {
    let my_peer_id = instance.peer_id();
    let node = instance.node_snapshot().await;
    let routes = instance.route_snapshots().await;
    let peer_snaps = instance.peer_snapshots().await;

    let mut direct_peers = HashSet::new();
    for ps in &peer_snaps {
        if !ps.directly_connected_conns.is_empty() || !ps.conns.is_empty() {
            direct_peers.insert(ps.peer_id);
        }
    }

    let mut ips = Vec::new();
    if let Some(ip) = node.ipv4_addr {
        ips.push(ip.address().to_string());
    }

    let mut by_ip: BTreeMap<String, PeerInfo> = BTreeMap::new();
    for r in &routes {
        if r.peer_id == my_peer_id {
            continue;
        }
        if r.feature_flag.as_ref().is_some_and(|f| f.is_public_server) {
            continue;
        }
        let Some(ip) = r
            .ipv4_addr
            .as_ref()
            .and_then(|inet| inet.address.as_ref())
            .map(|a| Ipv4Addr::from(a.addr).to_string())
        else {
            continue;
        };
        let route_kind = if r.cost <= 1 && direct_peers.contains(&r.peer_id) {
            "direct"
        } else if r.cost <= 1 {
            "direct"
        } else {
            "relay"
        };
        let name = if r.hostname.trim().is_empty() {
            ip.clone()
        } else {
            r.hostname.trim().to_string()
        };
        by_ip.insert(
            ip.clone(),
            PeerInfo {
                name,
                ip,
                online: true,
                route: route_kind.to_string(),
            },
        );
    }

    let peers: Vec<PeerInfo> = by_ip.into_values().collect();
    let online = !peer_snaps.is_empty() || !routes.is_empty();
    let peer_count = peers.len();

    MeshSnapshot {
        ips,
        hostname: node.hostname,
        online,
        peer_count,
        peers,
    }
}

async fn wait_for_virtual_ip(instance: &Arc<NativeCoreInstance>) -> Result<MeshSnapshot> {
    let deadline = time::Instant::now() + Duration::from_secs(25);
    loop {
        if let Some(err) = instance.latest_error() {
            bail!("{err}");
        }
        let snap = collect_snapshot(instance).await;
        if !snap.ips.is_empty() {
            return Ok(snap);
        }
        if time::Instant::now() >= deadline {
            bail!("timed out waiting for EasyTier virtual IP assignment");
        }
        time::sleep(Duration::from_millis(200)).await;
    }
}

fn peer_ip_16(addr: SocketAddr) -> [u8; 16] {
    match addr.ip() {
        IpAddr::V4(v4) => v4.to_ipv6_mapped().octets(),
        IpAddr::V6(v6) => v6.octets(),
    }
}

async fn run_host_mode(
    instance: Arc<NativeCoreInstance>,
    args: Arc<Args>,
    secret: [u8; 32],
    network_name: String,
    initial: MeshSnapshot,
    refresh: Arc<Notify>,
) -> Result<()> {
    let mut listener = instance
        .data_plane_tcp_bind(args.port, Duration::from_secs(15))
        .await
        .map_err(|e| anyhow!("data-plane bind failed: {e}"))?;

    emit(serde_json::json!({
        "type": "up",
        "ips": initial.ips,
        "hostname": initial.hostname,
        "networkName": network_name,
        "online": initial.online,
        "peerCount": initial.peer_count,
        "port": args.port.to_string(),
    }));

    // Periodic status emitter
    let inst_watch = instance.clone();
    let net_watch = network_name.clone();
    let refresh_watch = refresh.clone();
    tokio::spawn(async move {
        let mut last = initial;
        let mut tick = time::interval(Duration::from_secs(3));
        tick.set_missed_tick_behavior(time::MissedTickBehavior::Skip);
        loop {
            let forced = tokio::select! {
                _ = tick.tick() => false,
                _ = refresh_watch.notified() => true,
            };
            let next = collect_snapshot(&inst_watch).await;
            if forced || next != last {
                last = next.clone();
                emit(serde_json::json!({
                    "type": "status",
                    "ips": next.ips,
                    "hostname": next.hostname,
                    "networkName": net_watch,
                    "online": next.online,
                    "peerCount": next.peer_count,
                }));
            }
        }
    });

    let sem = Arc::new(Semaphore::new(MAX_ACTIVE_CONNS));
    loop {
        let (mut et_stream, peer_addr) = listener.accept().await.context("accept failed")?;
        let Ok(permit) = sem.clone().try_acquire_owned() else {
            continue;
        };
        let forward = args.forward.clone();
        tokio::spawn(async move {
            let _permit = permit;
            let Ok(Ok(mut upstream)) =
                time::timeout(BRIDGE_TIMEOUT, TcpStream::connect(&forward)).await
            else {
                return;
            };
            let _ = upstream.set_nodelay(true);
            let mut header = [0u8; 48];
            header[..32].copy_from_slice(&secret);
            header[32..48].copy_from_slice(&peer_ip_16(peer_addr));
            if time::timeout(BRIDGE_TIMEOUT, upstream.write_all(&header))
                .await
                .is_err()
            {
                return;
            }
            let _ = tokio::io::copy_bidirectional(&mut et_stream, &mut upstream).await;
        });
    }
}

async fn run_controller_mode(
    instance: Arc<NativeCoreInstance>,
    secret: [u8; 32],
    network_name: String,
    initial: MeshSnapshot,
    refresh: Arc<Notify>,
) -> Result<()> {
    let dial_listener = TcpListener::bind("127.0.0.1:0")
        .await
        .context("bind local dial bridge")?;
    let dial_addr = dial_listener.local_addr()?.to_string();

    emit(serde_json::json!({
        "type": "up",
        "ips": initial.ips,
        "hostname": initial.hostname,
        "networkName": network_name,
        "dialAddr": dial_addr,
        "online": initial.online,
        "peers": initial.peers,
    }));

    // Periodic peer & status watcher
    let inst_watch = instance.clone();
    let net_watch = network_name.clone();
    let refresh_watch = refresh.clone();
    tokio::spawn(async move {
        let mut last = initial;
        let mut tick = time::interval(Duration::from_secs(2));
        tick.set_missed_tick_behavior(time::MissedTickBehavior::Skip);
        loop {
            let forced = tokio::select! {
                _ = tick.tick() => false,
                _ = refresh_watch.notified() => true,
            };
            let next = collect_snapshot(&inst_watch).await;
            if forced || next != last {
                last = next.clone();
                emit(serde_json::json!({
                    "type": "status",
                    "ips": next.ips,
                    "hostname": next.hostname,
                    "networkName": net_watch,
                    "online": next.online,
                    "peers": next.peers,
                }));
            }
        }
    });

    let sem = Arc::new(Semaphore::new(MAX_ACTIVE_CONNS * 2));
    loop {
        let (mut local_stream, _) = dial_listener.accept().await.context("local accept failed")?;
        let Ok(permit) = sem.clone().try_acquire_owned() else {
            continue;
        };
        let inst = instance.clone();
        tokio::spawn(async move {
            let _permit = permit;
            let _ = local_stream.set_nodelay(true);

            let mut hdr = [0u8; 34];
            if time::timeout(BRIDGE_TIMEOUT, local_stream.read_exact(&mut hdr))
                .await
                .is_err()
            {
                return;
            }
            if hdr[..32].ct_eq(&secret).unwrap_u8() != 1 {
                return;
            }
            let target_len = u16::from_be_bytes([hdr[32], hdr[33]]) as usize;
            if target_len == 0 || target_len > 64 {
                return;
            }
            let mut target_buf = vec![0u8; target_len];
            if time::timeout(BRIDGE_TIMEOUT, local_stream.read_exact(&mut target_buf))
                .await
                .is_err()
            {
                return;
            }
            let Ok(target_str) = std::str::from_utf8(&target_buf) else {
                let _ = local_stream.write_all(b"\x01invalid target\n").await;
                return;
            };
            let Ok(target_addr) = target_str.parse::<SocketAddr>() else {
                let _ = local_stream.write_all(b"\x01invalid target addr\n").await;
                return;
            };

            match inst.data_plane_tcp_connect(target_addr, CONNECT_TIMEOUT).await {
                Ok(mut et_stream) => {
                    if local_stream.write_all(&[0x00]).await.is_err() {
                        return;
                    }
                    let _ = tokio::io::copy_bidirectional(&mut local_stream, &mut et_stream).await;
                }
                Err(err) => {
                    let msg = format!("\x01{err}\n");
                    let _ = local_stream.write_all(msg.as_bytes()).await;
                }
            }
        });
    }
}

#[tokio::main]
async fn main() -> Result<()> {
    install_parent_death_signal();
    let args = Arc::new(Args::parse());

    let stdin = tokio::io::stdin();
    let mut lines = BufReader::new(stdin).lines();
    let first_line = match lines.next_line().await {
        Ok(Some(line)) => line,
        _ => {
            emit_error("the app sent no init command");
            std::process::exit(1);
        }
    };
    let init: InitCmd = match serde_json::from_str::<InitCmd>(&first_line) {
        Ok(cmd) if cmd.cmd == "init" => cmd,
        _ => {
            emit_error("first stdin line must be init");
            std::process::exit(1);
        }
    };
    let secret = match decode_secret(&init.secret) {
        Ok(s) => s,
        Err(err) => {
            emit_error(&err.to_string());
            std::process::exit(1);
        }
    };
    let toml_str = match build_toml_config(&args, &init) {
        Ok(s) => s,
        Err(err) => {
            emit_error(&err.to_string());
            std::process::exit(1);
        }
    };

    emit(serde_json::json!({
        "type": "state",
        "state": "Starting",
    }));

    let cfg = match TomlConfigLoader::new_from_str(&toml_str) {
        Ok(c) => c,
        Err(err) => {
            emit_error(&format!("invalid EasyTier config: {err}"));
            std::process::exit(1);
        }
    };
    let instance = match create_native_instance(cfg) {
        Ok(inst) => inst,
        Err(err) => {
            emit_error(&format!("create EasyTier instance failed: {err}"));
            std::process::exit(1);
        }
    };

    if let Err(err) = instance.start().await {
        emit_error(&format!("start EasyTier failed: {err}"));
        let _ = time::timeout(Duration::from_secs(2), instance.stop()).await;
        std::process::exit(1);
    }

    let shutdown_notify = Arc::new(Notify::new());
    let refresh_notify = Arc::new(Notify::new());

    // Watch stdin commands (refresh / stop / EOF)
    {
        let shutdown = shutdown_notify.clone();
        let refresh = refresh_notify.clone();
        tokio::spawn(async move {
            while let Ok(Some(line)) = lines.next_line().await {
                if let Ok(cmd) = serde_json::from_str::<GenericCmd>(&line) {
                    match cmd.cmd.as_str() {
                        "refresh" => refresh.notify_one(),
                        "stop" => break,
                        _ => {}
                    }
                }
            }
            shutdown.notify_one();
        });
    }

    // Watch OS termination signals
    {
        let shutdown = shutdown_notify.clone();
        tokio::spawn(async move {
            let _ = tokio::signal::ctrl_c().await;
            shutdown.notify_one();
        });
    }

    #[cfg(unix)]
    {
        let shutdown = shutdown_notify.clone();
        tokio::spawn(async move {
            if let Ok(mut sigterm) =
                tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())
            {
                sigterm.recv().await;
                shutdown.notify_one();
            }
        });
    }

    let initial = tokio::select! {
        res = wait_for_virtual_ip(&instance) => match res {
            Ok(snap) => snap,
            Err(err) => {
                emit_error(&err.to_string());
                let _ = time::timeout(Duration::from_secs(2), instance.stop()).await;
                std::process::exit(1);
            }
        },
        _ = shutdown_notify.notified() => {
            let _ = time::timeout(Duration::from_secs(2), instance.stop()).await;
            return Ok(());
        }
    };

    let network_name = init.network_name.trim().to_string();
    let runner = async {
        match args.mode {
            Mode::Host => {
                run_host_mode(
                    instance.clone(),
                    args.clone(),
                    secret,
                    network_name,
                    initial,
                    refresh_notify.clone(),
                )
                .await
            }
            Mode::Controller => {
                run_controller_mode(
                    instance.clone(),
                    secret,
                    network_name,
                    initial,
                    refresh_notify.clone(),
                )
                .await
            }
        }
    };

    let exit_code = tokio::select! {
        res = runner => {
            if let Err(err) = res {
                emit_error(&err.to_string());
                1
            } else {
                0
            }
        }
        _ = shutdown_notify.notified() => 0,
    };

    let _ = time::timeout(Duration::from_secs(2), instance.stop()).await;
    if exit_code != 0 {
        std::process::exit(exit_code);
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use easytier_core::config::toml::ConfigLoader;
    use easytier::proto::acl::{Action, ChainType, Protocol};

    /// The rules are written as plain numbers, so check what EasyTier makes of them: a renumbered or renamed
    /// field would otherwise open every port to the whole network again.
    #[test]
    fn network_members_reach_only_the_served_port() {
        let init: InitCmd = serde_json::from_str(
            r#"{"cmd":"init","secret":"","networkName":"net","networkSecret":"secret"}"#,
        )
        .unwrap();
        for (mode, tcp_ports) in [("host", vec!["47820"]), ("controller", vec![])] {
            let args = Args::parse_from(["easytier-helper", "--mode", mode, "--port", "47820"]);
            let config = TomlConfigLoader::new_from_str(&build_toml_config(&args, &init).unwrap()).unwrap();
            let flags = config.get_flags();
            assert!(flags.disable_kcp_input && flags.disable_quic_input, "{mode}");
            let chains = config.get_acl().unwrap().acl_v1.unwrap().chains;
            for kind in [ChainType::Inbound, ChainType::Forward] {
                let chain = chains.iter().find(|c| c.chain_type == kind as i32).unwrap();
                assert!(chain.enabled, "{mode}: {kind:?}");
                assert_eq!(chain.default_action, Action::Drop as i32, "{mode}: {kind:?}");
                let tcp: Vec<_> = chain
                    .rules
                    .iter()
                    .filter(|r| r.protocol != Protocol::Icmp as i32)
                    .inspect(|r| assert_eq!(r.protocol, Protocol::Tcp as i32))
                    .flat_map(|r| r.ports.clone())
                    .collect();
                let expected = if kind == ChainType::Inbound { tcp_ports.clone() } else { vec![] };
                assert_eq!(tcp, expected, "{mode}: {kind:?}");
            }
        }
    }
}
