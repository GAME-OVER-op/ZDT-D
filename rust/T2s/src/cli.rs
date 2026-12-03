use crate::upstream::ProxyProtocol;
use anyhow::{anyhow, Result};
use clap::{Parser, ValueEnum};
use std::{net::IpAddr, path::{Path, PathBuf}};

pub const ROOT_API_DIR: &str = "/data/adb/modules/ZDT-D/api";
pub const ROOT_TOKEN_FILE: &str = "/data/adb/modules/ZDT-D/api/token";

#[derive(Clone, Copy, Debug, PartialEq, Eq, ValueEnum)]
pub enum BackendMode {
    /// Balance traffic across all GREEN backends (default).
    Balance,
    /// Use backend priority groups; fall back to the next group only when the previous group has no GREEN backend.
    Priority,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PriorityZeroMode {
    /// No special direct marker in the priority list.
    None,
    /// `--socks-port 0`: run without SOCKS backends and use only direct access.
    DirectOnly,
    /// `--socks-port 0,1145,...`: try direct first, then fall back to SOCKS priority.
    DirectFirst,
    /// `--socks-port 1145,...,0`: use SOCKS priority only; block direct fallback when servers are dead.
    BlockDirectFallback,
}

#[derive(Clone, Debug, Parser)]
#[command(
    name = "t2s",
    about = "TCP/UDP proxy router for ZDT-D",
    long_about = "t2s routes TCP traffic through SOCKS5, SOCKS4(a), or HTTP/1.1, HTTP/2 and HTTP/3 CONNECT backends. Only SOCKS5 supports proxied UDP. Root mode supports explicit targets and transparent SO_ORIGINAL_DST/TPROXY traffic. --non-root turns the listener into an app-owned authenticated SOCKS5 router for Android VpnService/tun2socks pipelines.",
    after_help = r#"QUICK START (Android, transparent mode)
  1) Run t2s (transparent mode usually requires root):
       t2s --socks-host 1.2.3.4 --socks-port 1080 --web-socket

  2) Redirect local traffic to the internal listener (example; adapt to your setup):
       iptables -t nat -A OUTPUT -p tcp -j REDIRECT --to-ports 11290

QUICK START (Android, non-root router mode)
  The app creates <api-dir>/token first, then starts:
       t2s --non-root --api-dir <app-private-api-dir> \
           --socks-host 127.0.0.1 --socks-port 1080 --web-socket

  The inbound SOCKS5 listener then requires RFC1929 credentials:
       username: zdtd
       password: contents of <api-dir>/token

PORTS
  Internal listener:
    --listen-addr/--listen-port   (default 127.0.0.1:11290)
  External listener (optional):
    --external-port <PORT>        (binds 0.0.0.0:<PORT>)

UI
  Web panel:
    http://<web_addr>:<web_port>/ (default 127.0.0.1:8000)

NOTES
  * Domain in Connections is best-effort from HTTP Host / CONNECT / TLS SNI.
  * Power save: when there are no active connections and no UI clients, background checks go to sleep
    and poll backends every 1-3 minutes (wakes instantly on new connection).
  * TCP is always available. UDP TPROXY is started when ZDT-D setting tproxy_enabled=true.
  * --non-root accepts authenticated SOCKS5 CONNECT and UDP ASSOCIATE on loopback.
  * --non-root never reads ZDT-D root module/runtime paths.
  * t2s does not implement a DNS resolver; DNS policy is managed externally.
"#,
    arg_required_else_help = true
)]
pub struct Args {
    /// Run as an app-owned non-root SOCKS router. In this mode t2s accepts
    /// authenticated SOCKS5 CONNECT and UDP ASSOCIATE traffic on loopback and
    /// never uses TPROXY, SO_ORIGINAL_DST, ZDT-D root settings, or root-owned
    /// runtime paths.
    #[arg(long, default_value_t=false)]
    pub non_root: bool,

    #[arg(long, default_value="127.0.0.1")]
    pub listen_addr: String,
    #[arg(long, default_value_t=11290)]
    pub listen_port: u16,

    /// Optional external TCP listener on 0.0.0.0:<external_port> (0 disables).
    /// Useful when you want to accept traffic from other devices or when local listen_addr must stay 127.0.0.1.
    #[arg(long, default_value_t=0)]
    pub external_port: u16,

    #[arg(long, default_value="", help="Upstream proxy host(s), comma-separated. Not required for priority direct-only mode (--socks-port 0).")]
    pub socks_host: String,
    #[arg(long, required=true, help="Upstream proxy port(s), comma-separated")]
    pub socks_port: String,
    #[arg(long)]
    pub socks_user: Option<String>,
    #[arg(long)]
    pub socks_pass: Option<String>,

    /// Upstream proxy protocol for all configured backends. Old setups omit this
    /// flag and keep using SOCKS5. Accepted: socks5, socks4, http, h2, h3.
    #[arg(long, value_parser=ProxyProtocol::parse, help="Upstream proxy override: socks4, http, h2 or h3; omitted uses SOCKS5")]
    pub proxy_protocol: Option<ProxyProtocol>,
    /// Enable TLS for HTTP/1.1 or H2 with the given certificate name. H3 uses TLS
    /// regardless; an empty name uses the backend IP as the certificate identity.
    #[arg(long, help="TLS certificate name for http/h2/h3; http/h2 are cleartext without this flag")]
    pub proxy_tls_name: Option<String>,

    #[arg(long, default_value="", help="Optional SOCKS5 wrapper host. Empty disables Wrapped SOCKS5.")]
    pub wrapped_socks_host: String,
    #[arg(long, default_value_t=0, help="Optional SOCKS5 wrapper port. 0 disables Wrapped SOCKS5.")]
    pub wrapped_socks_port: u16,
    #[arg(long)]
    pub wrapped_socks_user: Option<String>,
    #[arg(long)]
    pub wrapped_socks_pass: Option<String>,

    #[arg(long, value_enum, default_value = "balance", help="Proxy backend selection mode: balance or priority")]
    pub backend_mode: BackendMode,
    #[arg(long, help="Priority groups for --backend-mode priority. Example: 1145,1146;1147. If omitted, --socks-port order is used as 1145;1146;1147")]
    pub backend_priority: Option<String>,
    #[arg(long, default_value_t=false, help="Enable speed-aware soft fallback in priority mode. Keeps normal priority unchanged unless a higher-priority GREEN backend is throughput-limited, then probes lower GREEN backends with real new connections and temporarily shifts new connections without killing existing ones.")]
    pub priority_speed_aware: bool,

    #[arg(long)]
    pub target_host: Option<String>,
    #[arg(long)]
    pub target_port: Option<u16>,

    #[arg(long, default_value_t=65536)]
    pub buffer_size: u32,

    #[arg(long, default_value_t=600, help="Idle timeout seconds (0 disables)")]
    pub idle_timeout: u32,
    #[arg(long, default_value_t=8)]
    pub connect_timeout: u32,
    /// Compatibility flag (kept for parity with the Python version). Currently a no-op in the Rust port.
    #[arg(long, default_value_t=false)]
    pub enable_http2: bool,

    #[arg(long, default_value_t=100)]
    pub max_conns: u32,

    #[arg(long, default_value_t=false)]
    pub web_socket: bool,
    #[arg(long, default_value="127.0.0.1")]
    pub web_addr: String,
    #[arg(long, default_value_t=8000)]
    pub web_port: u16,

    #[arg(long, default_value_t=0.0, help="Download throttling in Mbit/s (0 disables)")]
    pub download_limit_mbit: f64,

    /// Disable t2s-to-t2s coordination. By default, instances that forward to
    /// the same backend set (seen via the shared ZDT-D API metadata) elect one
    /// health leader and followers import its backend snapshot instead of
    /// probing the same proxies themselves.
    #[arg(long, default_value_t=false)]
    pub no_peer_coordination: bool,

    /// Disable cross-instance backend dial serialization. By default the TCP
    /// connect + SOCKS handshake phase to each backend is serialized across
    /// cooperating t2s instances (and concurrent dials in this process) with a
    /// filesystem flock, because some local proxies break when they must accept
    /// two clients at the same moment. Established relays are never serialized.
    #[arg(long, default_value_t=false)]
    pub no_serialize_backend_connects: bool,

    /// Extra hold time (ms) on the per-backend dial lock after a successful
    /// handshake, so two handshakes to the same fragile backend never overlap
    /// even approximately. 0 disables the stagger.
    #[arg(long, default_value_t=100)]
    pub connect_stagger_ms: u64,

    #[arg(long, default_value="/data/adb/modules/ZDT-D/api", help="ZDT-D API root directory. t2s metadata is written under <api-dir>/t2s. In --non-root mode this must be an app-owned directory.")]
    pub api_dir: String,
    #[arg(long, default_value="", help="API token file. Root default: /data/adb/modules/ZDT-D/api/token. Non-root default: <api-dir>/token.")]
    pub token_file: String,
    #[arg(long, default_value="", help="Stable t2s instance id for metadata/API responses. Auto-generated when omitted.")]
    pub instance_id: String,
    #[arg(long, default_value="", help="Owning ZDT-D program id, e.g. sing-box, wireproxy, myproxy.")]
    pub program: String,
    #[arg(long, default_value="", help="Owning ZDT-D profile name, if any.")]
    pub profile: String,
    #[arg(long, default_value="", help="Owning ZDT-D scope, e.g. profile/sing-box/main. Auto-derived when omitted.")]
    pub scope: String,

}

impl Args {
    pub fn parse_and_normalize() -> Result<Self> {
        Args::parse().validate()
    }

    pub(crate) fn validate(mut self) -> Result<Self> {
        let a = &mut self;
        if (a.target_host.is_some() && a.target_port.is_none()) || (a.target_host.is_none() && a.target_port.is_some()) {
            return Err(anyhow!("--target-host and --target-port must be used together"));
        }
        let wrapped_host_set = !a.wrapped_socks_host.trim().is_empty();
        let wrapped_port_set = a.wrapped_socks_port != 0;
        if wrapped_host_set ^ wrapped_port_set {
            return Err(anyhow!("--wrapped-socks-host and --wrapped-socks-port must be used together, or both left empty"));
        }
        let wrapped_user_set = a.wrapped_socks_user.as_deref().is_some_and(|s| !s.trim().is_empty());
        let wrapped_pass_set = a.wrapped_socks_pass.as_deref().is_some_and(|s| !s.is_empty());
        if wrapped_user_set ^ wrapped_pass_set {
            return Err(anyhow!("--wrapped-socks-user and --wrapped-socks-pass must both be set or both empty"));
        }
        let protocol = a.upstream_protocol();
        if protocol != ProxyProtocol::Socks5 && (wrapped_host_set || wrapped_user_set || wrapped_pass_set) {
            return Err(anyhow!("wrapped SOCKS is only supported with --proxy-protocol socks5"));
        }
        if protocol == ProxyProtocol::Socks4 && a.socks_pass.as_deref().is_some_and(|pass| !pass.is_empty()) {
            return Err(anyhow!("SOCKS4 uses --socks-user as its user ID and does not support --socks-pass"));
        }
        if protocol.supports_tls_name() {
            match (&a.socks_user, &a.socks_pass) {
                (None, None) => {}
                (Some(user), Some(pass)) => crate::upstream::validate_basic_auth(user, pass)?,
                _ => return Err(anyhow!("HTTP proxies require both --socks-user and --socks-pass for Basic authentication")),
            }
        }
        if let Some(name) = a.proxy_tls_name.as_deref() {
            if !protocol.supports_tls_name() {
                return Err(anyhow!("--proxy-tls-name requires --proxy-protocol http, h2 or h3"));
            }
            let name = name.trim();
            if !name.is_empty() && rustls::pki_types::ServerName::try_from(name).is_err() {
                return Err(anyhow!("--proxy-tls-name must be a bare hostname or IP address"));
            }
            a.proxy_tls_name = Some(name.to_owned());
        }
        a.validate_priority_zero_mode()?;
        if !a.socks_ports().is_empty() && a.socks_hosts().is_empty() {
            return Err(anyhow!("--socks-host is required when --socks-port contains backend ports"));
        }
        if a.non_root {
            a.validate_non_root()?;
        }
        Ok(self)
    }

    fn validate_non_root(&self) -> Result<()> {
        if self.target_host.is_some() || self.target_port.is_some() {
            return Err(anyhow!("--target-host/--target-port are not available with --non-root; the target must come from SOCKS5 CONNECT"));
        }
        if self.external_port != 0 {
            return Err(anyhow!("--external-port is not available with --non-root"));
        }
        ensure_loopback_addr("--listen-addr", &self.listen_addr)?;
        ensure_loopback_addr("--web-addr", &self.web_addr)?;

        let api_dir = self.api_dir.trim();
        if api_dir.is_empty() {
            return Err(anyhow!("--api-dir is required with --non-root"));
        }
        if !Path::new(api_dir).is_absolute() {
            return Err(anyhow!("--api-dir must be an absolute app-owned path with --non-root"));
        }
        if is_root_owned_runtime_path(api_dir) {
            return Err(anyhow!("--api-dir must point to app-owned storage with --non-root, got {api_dir}"));
        }
        let token_file = self.token_file.trim();
        if !token_file.is_empty() {
            if !Path::new(token_file).is_absolute() {
                return Err(anyhow!("--token-file must be an absolute app-owned path with --non-root"));
            }
            if is_root_owned_runtime_path(token_file) {
                return Err(anyhow!("--token-file must point to app-owned storage with --non-root"));
            }
        }
        Ok(())
    }

    fn socks_port_tokens(&self) -> Vec<&str> {
        self.socks_port
            .split(',')
            .map(|s| s.trim())
            .filter(|s| !s.is_empty())
            .collect()
    }

    fn validate_priority_zero_mode(&self) -> Result<()> {
        let tokens = self.socks_port_tokens();
        let zero_positions: Vec<usize> = tokens
            .iter()
            .enumerate()
            .filter_map(|(idx, p)| if *p == "0" { Some(idx) } else { None })
            .collect();

        if zero_positions.is_empty() {
            return Ok(());
        }

        if self.backend_mode != BackendMode::Priority {
            return Err(anyhow!("port 0 is allowed only with --backend-mode priority"));
        }
        if zero_positions.len() > 1 {
            return Err(anyhow!("port 0 may appear only once in --socks-port"));
        }

        let zero_idx = zero_positions[0];
        let last_idx = tokens.len().saturating_sub(1);
        if zero_idx != 0 && zero_idx != last_idx {
            return Err(anyhow!("port 0 is allowed only at the beginning or at the end of --socks-port in priority mode"));
        }

        if self.backend_priority
            .as_deref()
            .map(|s| s.split([',', ';']).any(|p| p.trim() == "0"))
            .unwrap_or(false)
        {
            return Err(anyhow!("port 0 is supported only in --socks-port, not in --backend-priority"));
        }

        Ok(())
    }

    pub fn priority_zero_mode(&self) -> PriorityZeroMode {
        if self.backend_mode != BackendMode::Priority {
            return PriorityZeroMode::None;
        }

        let tokens = self.socks_port_tokens();
        if tokens.len() == 1 && tokens[0] == "0" {
            return PriorityZeroMode::DirectOnly;
        }
        if tokens.first().copied() == Some("0") {
            return PriorityZeroMode::DirectFirst;
        }
        if tokens.last().copied() == Some("0") {
            return PriorityZeroMode::BlockDirectFallback;
        }
        PriorityZeroMode::None
    }

    pub fn socks_hosts(&self) -> Vec<String> {
        self.socks_host.split(',').map(|s| s.trim().to_string()).filter(|s| !s.is_empty()).collect()
    }

    pub fn socks_ports(&self) -> Vec<u16> {
        self.socks_port.split(',')
            .filter_map(|p| p.trim().parse::<u16>().ok())
            .filter(|p| *p != 0)
            .collect()
    }

    pub fn socks4_upstream(&self) -> bool {
        self.upstream_protocol() == ProxyProtocol::Socks4
    }

    pub fn upstream_protocol(&self) -> ProxyProtocol {
        self.proxy_protocol.unwrap_or(ProxyProtocol::Socks5)
    }

    pub fn upstream_supports_udp(&self) -> bool {
        self.upstream_protocol().supports_udp()
    }

    pub fn backend_auth(&self) -> Option<(String, String)> {
        match (&self.socks_user, &self.socks_pass) {
            (Some(user), _) if self.socks4_upstream() => Some((user.clone(), String::new())),
            (Some(user), Some(pass)) => Some((user.clone(), pass.clone())),
            _ => None,
        }
    }

    pub fn wrapped_socks_auth(&self) -> Option<(String, String)> {
        match (self.wrapped_socks_user.clone(), self.wrapped_socks_pass.clone()) {
            (Some(u), Some(p)) if !u.trim().is_empty() && !p.is_empty() => Some((u.trim().to_string(), p)),
            _ => None,
        }
    }

    pub fn token_file_path(&self) -> PathBuf {
        let explicit = self.token_file.trim();
        if !explicit.is_empty() {
            return PathBuf::from(explicit);
        }
        if self.non_root {
            return PathBuf::from(self.api_dir.trim()).join("token");
        }
        PathBuf::from(ROOT_TOKEN_FILE)
    }

    pub fn runtime_mode(&self) -> &'static str {
        if self.non_root { "non-root" } else { "root" }
    }
}

fn ensure_loopback_addr(flag: &str, raw: &str) -> Result<()> {
    let ip: IpAddr = raw
        .trim()
        .parse()
        .map_err(|_| anyhow!("{flag} must be a numeric loopback IP address with --non-root"))?;
    if !ip.is_loopback() {
        return Err(anyhow!("{flag} must be loopback-only with --non-root, got {raw}"));
    }
    Ok(())
}

fn is_root_owned_runtime_path(raw: &str) -> bool {
    let path = raw.trim();
    path == ROOT_API_DIR
        || path == ROOT_TOKEN_FILE
        || path.starts_with("/data/adb/")
        || path.starts_with("/data/local/")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn legacy_argv() -> Vec<&'static str> {
        vec!["t2s", "--socks-host", "127.0.0.1", "--socks-port", "1080"]
    }

    #[test]
    fn legacy_invocation_without_protocol_stays_socks5() {
        let mut argv = legacy_argv();
        argv.extend(["--enable-http2", "--socks-user", "user", "--socks-pass", "pass"]);
        let args = Args::parse_from(argv).validate().unwrap();
        assert!(args.enable_http2); // Historical no-op, not a transport choice.
        assert!(args.proxy_protocol.is_none());
        assert_eq!(args.upstream_protocol(), ProxyProtocol::Socks5);
        assert!(args.upstream_supports_udp());
        assert!(crate::upstream_config(&args, args.backend_auth().as_ref()).is_none());
        assert!(args.proxy_tls_name.is_none());
        assert_eq!(args.socks_hosts(), vec!["127.0.0.1".to_string()]);
        assert_eq!(args.socks_ports(), vec![1080]);
    }

    #[test]
    fn new_protocol_flag_is_accepted() {
        for (raw, expected) in [
            ("socks5", "socks5"),
            ("socks4", "socks4"),
            ("http", "http"),
            ("h2", "h2"),
            ("h3", "h3"),
        ] {
            let mut argv = legacy_argv();
            argv.extend_from_slice(&["--proxy-protocol", raw]);
            let args = Args::parse_from(argv);
            assert_eq!(args.upstream_protocol().as_str(), expected);
        }
    }

    #[test]
    fn tls_name_and_credentials_stay_independent() {
        let mut argv = legacy_argv();
        argv.extend_from_slice(&[
            "--proxy-protocol", "h2",
            "--proxy-tls-name", "proxy.example.com",
            "--socks-user", "user",
            "--socks-pass", "pass",
        ]);
        let args = Args::parse_from(argv);
        assert_eq!(args.proxy_protocol, Some(ProxyProtocol::Http2Connect));
        assert_eq!(args.proxy_tls_name.as_deref(), Some("proxy.example.com"));
        assert_eq!(args.socks_user.as_deref(), Some("user"));
        assert_eq!(args.socks_pass.as_deref(), Some("pass"));
    }

    #[test]
    fn socks4a_normalizes_and_uses_user_id_without_password() {
        let mut argv = legacy_argv();
        argv.extend(["--proxy-protocol", "socks4a", "--socks-user", "operator"]);
        let args = Args::parse_from(&argv).validate().unwrap();
        assert!(args.socks4_upstream());
        assert_eq!(args.backend_auth(), Some(("operator".to_owned(), String::new())));
        assert!(!args.upstream_supports_udp());
        argv.extend(["--socks-pass", "ignored"]);
        assert!(Args::parse_from(argv).validate().is_err());
    }

    #[test]
    fn wrapper_and_tls_flags_must_match_upstream() {
        let mut argv = legacy_argv();
        argv.extend(["--proxy-protocol", "h3", "--wrapped-socks-host", "localhost", "--wrapped-socks-port", "1081"]);
        assert!(Args::parse_from(argv).validate().is_err());

        let mut argv = legacy_argv();
        argv.extend(["--proxy-tls-name", "proxy.test"]);
        assert!(Args::parse_from(&argv).validate().is_err());
        argv.extend(["--proxy-protocol", "http"]);
        assert!(Args::parse_from(&argv).validate().is_ok());
        let mut argv = legacy_argv();
        argv.extend(["--proxy-protocol", "http", "--proxy-tls-name", "proxy.test:443"]);
        assert!(Args::parse_from(argv).validate().is_err());
    }
}
