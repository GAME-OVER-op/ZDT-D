use anyhow::Result;

use std::{
    panic::{self, AssertUnwindSafe},
    path::Path,
    sync::atomic::{AtomicBool, Ordering},
    thread,
    time::{Duration, Instant},
};
use crate::{
    platform::android::{boot, selinux::SelinuxGuard},
    iptables::backup as iptables_backup,
    programs::components,
    programs::registry::{self as program, ProgramId},
    programs::{amneziawg, byedpi, dnscrypt, dpitunnel, myproxy, myprogram, nfqws, nfqws::secondary as nfqws2, openvpn, operaproxy, tor, tgwsproxy, tun2socks, myvpn, mihomo, mieru, urnetwork},
    programs::{singbox, singbox::lx as singbox_lx, wireproxy, hysteria2},
    features::stats,
    settings,
    runtime::plan::RuntimePlan,
    common::process::shell,
    runtime::stop,
};

static START_PARTIAL: AtomicBool = AtomicBool::new(false);

fn reset_start_partial() {
    START_PARTIAL.store(false, Ordering::SeqCst);
}

fn mark_start_partial() {
    START_PARTIAL.store(true, Ordering::SeqCst);
}

pub fn last_start_partial() -> bool {
    START_PARTIAL.load(Ordering::SeqCst)
}

/// Start all enabled services and apply iptables rules.
///
/// Note: iptables backup should already exist (created by daemon on first run).
pub fn start_full() -> Result<()> {
    reset_start_partial();
    components::reset_missing_component_reported();
    // Clean only the main user-facing log before the first visible startup line.
    // Do not delete profile logs yet: on hot daemon replacement we may adopt an
    // already-running runtime and should not erase active process logs.
    let _ = crate::logging::truncate_log_file();

    crate::logging::user_info("Запуск: инициализация");
    log::info!("startup initialization: waiting for sys.boot_completed=1 ...");
    boot::wait_for_boot_completed()?;
    log::info!("startup initialization: boot completed");
    wait_android_runtime_ready_best_effort();

    settings::ensure_minimal_program_layouts()?;
    crate::runtime::sanitize::sanitize_runtime_files_best_effort();

    if can_adopt_existing_runtime() {
        crate::features::captive_portal::sync_from_settings_best_effort();
        final_sync_runtime_settings_best_effort("adopted runtime");
        crate::runtime::state::write_running(false, true).ok();
        crate::logging::user_info("Инициализация завершена");
        return Ok(());
    }

    crate::runtime::internet_wait::wait_before_start_if_needed();

    truncate_profile_logs();
    crate::logging::user_info("Подготовка: запуск");

    // Backup baseline iptables before any rule changes (only once on first launch).
    iptables_backup::ensure_backup_if_first_launch()?;

    // Disable captive portal checks while running.
    // Some firmwares honor different knobs; set all of them best-effort.
    let _ = shell::ok_sh("settings put global captive_portal_detection_enabled 0");
    let _ = shell::ok_sh("settings put global captive_portal_server localhost");
    let _ = shell::ok_sh("settings put global captive_portal_mode 0");

    // Ensure ports/queue numbers do not collide across programs.
    crate::programs::ports::normalize_ports()?;

    // Optional temporary SELinux Permissive while we touch iptables and start daemons.
    // Controlled by setting/setting.json: selinux_permissive_enabled (default: false).
    let _selinux = SelinuxGuard::enter_permissive_if_enforcing()?;

    // Apply persistent IPv4 forwarding state before VPN/TUN and routing programs start.
    crate::platform::android::sysctl::apply_start_settings_best_effort();

    // Use one normalized API-settings snapshot for the coordinated startup stages.
    // Backend validation runs first because some readers may normalize/heal their files;
    // RuntimePlan is built afterwards so claims reflect that post-validation state.
    let preflight_started = Instant::now();
    let startup_api_settings = settings::load_api_settings().unwrap_or_default();
    let mut start_plan_had_warning = validate_backend_start_plans_best_effort(&startup_api_settings);
    let runtime_plan = RuntimePlan::build_with_settings(startup_api_settings);
    let vpn_claims = runtime_plan.validate_vpn_claims_unique();
    if let Err(e) = &vpn_claims {
        start_plan_had_warning = true;
        log::warn!("start plan warning: vpn claims: {e:#}");
    }
    if start_plan_had_warning {
        mark_start_partial();
    }
    log::info!(
        "startup stage=settings-preflight elapsed_ms={} warning={start_plan_had_warning}",
        preflight_started.elapsed().as_millis(),
    );

    crate::logging::user_info("Подготовка: восстановление базовых iptables");
    // Restore baseline iptables before applying rules (prevents leftovers between starts).
    if settings::iptables_backup_path().exists() {
        iptables_backup::reset_tables_then_restore_backup()?;
    } else {
        log::warn!("iptables backup missing -> skipping restore baseline");
    }
    crate::runtime::refresh::clear_routing_cache();
    crate::runtime::apply::clear();

    // Start dnscrypt first (must be before other programs).
        std::thread::spawn(|| {
            if let Err(e) = dnscrypt::start_if_enabled() {
                log::error!("dnscrypt start failed: {:#}", e);
            }
        });

    // Run NFQUEUE-based programs together first, then wait until both are done.
    let nfqws_handle = thread::spawn(nfqws::start_active_profiles);
    let nfqws2_handle = thread::spawn(nfqws2::start_active_profiles);
    wait_start_group(
        "nfqueue",
        vec![(ProgramId::Nfqws.canonical(), nfqws_handle), (ProgramId::Nfqws2.canonical(), nfqws2_handle)],
    );

    // Then start DPI/tunnel stack in parallel and wait for all of them.
    let dpitunnel_handle = thread::spawn(dpitunnel::start_active_profiles);
    let byedpi_handle = thread::spawn(byedpi::start_active_profiles);
    let singbox_api_settings: settings::ApiSettings = runtime_plan.api_settings().clone();
    let singbox_handle = thread::spawn(move || {
        singbox::start_t2s_if_enabled_with_settings(&singbox_api_settings)
    });
    let singbox_lx_api_settings: settings::ApiSettings = runtime_plan.api_settings().clone();
    let singbox_lx_handle = thread::spawn(move || {
        singbox_lx::start_t2s_if_enabled_with_settings(&singbox_lx_api_settings)
    });
    let hysteria2_handle = thread::spawn(hysteria2::start_t2s_if_enabled);
    wait_start_group(
        "dpi-stack",
        vec![
            (ProgramId::DpiTunnel.canonical(), dpitunnel_handle),
            (ProgramId::ByeDpi.canonical(), byedpi_handle),
            (ProgramId::SingBox.api_id(), singbox_handle),
            (ProgramId::SingBoxLx.api_id(), singbox_lx_handle),
            (ProgramId::Hysteria2.canonical(), hysteria2_handle),
        ],
    );

    // Independent proxy helpers can start together after the DPI stack is ready.
    // VPN/netd and operaproxy still remain ordered after this group.
    let wireproxy_api_settings: settings::ApiSettings = runtime_plan.api_settings().clone();
    let wireproxy_handle = thread::spawn(move || {
        wireproxy::start_if_enabled_with_settings(&wireproxy_api_settings)
    });
    let myproxy_handle = thread::spawn(myproxy::start_if_enabled);
    let myprogram_handle = thread::spawn(myprogram::start_if_enabled);
    let tgwsproxy_handle = thread::spawn(tgwsproxy::start_if_enabled);
    wait_start_group(
        "proxy-programs",
        vec![
            (ProgramId::WireProxy.canonical(), wireproxy_handle),
            (ProgramId::MyProxy.canonical(), myproxy_handle),
            (ProgramId::MyProgram.canonical(), myprogram_handle),
            (ProgramId::TgwsProxy.canonical(), tgwsproxy_handle),
        ],
    );

    // VPN/netd profile programs: launch VPN engines, wait for TUN, then apply Android netd routing once.
    // VPN profile failures are best-effort: log to console/profile logs and continue the rest of startup.
    let hotspot_vpn_selection = runtime_plan
        .hotspot_vpn_selection()
        .map(|(program, profile)| (program.to_string(), profile.to_string()));
    let vpn_expected = runtime_plan.vpn_expected();
    let mut vpn_profiles = Vec::new();
    match vpn_claims {
        Ok(()) => {
            // Preserve the exact engine order while reusing the one startup settings snapshot.
            // Engines that do not consult API settings keep their original entrypoints.
            macro_rules! start_netd_engine {
                ($log_label:expr, $user_message:expr, $start_expr:expr) => {{
                    match $start_expr {
                        Ok(items) => vpn_profiles.extend(items),
                        Err(e) => {
                            log::warn!("{} startup failed, continuing: {e:#}", $log_label);
                            mark_start_partial();
                            if !components::report_missing_components(&e) {
                                crate::logging::user_warn($user_message);
                            }
                        }
                    }
                }};
            }

            start_netd_engine!(
                "openvpn",
                "OpenVPN: ошибка запуска, запуск продолжен",
                openvpn::start_profiles_for_netd_with_settings(runtime_plan.api_settings())
            );
            start_netd_engine!(
                "amneziawg",
                "AmneziaWG: ошибка запуска, запуск продолжен",
                amneziawg::start_profiles_for_netd_with_settings(runtime_plan.api_settings())
            );
            start_netd_engine!(
                "tun2socks",
                "tun2socks: ошибка запуска, запуск продолжен",
                tun2socks::start_profiles_for_netd()
            );
            start_netd_engine!(
                "myvpn",
                "myvpn: ошибка запуска, запуск продолжен",
                myvpn::start_profiles_for_netd()
            );
            start_netd_engine!(
                "mihomo",
                "mihomo: ошибка запуска, запуск продолжен",
                mihomo::start_profiles_for_netd_with_settings(runtime_plan.api_settings())
            );
            start_netd_engine!(
                "mieru",
                "mieru: ошибка запуска, запуск продолжен",
                mieru::start_profiles_for_netd_with_settings(runtime_plan.api_settings())
            );
            start_netd_engine!(
                "sing-box vpn",
                "sing-box: ошибка запуска, запуск продолжен",
                singbox::start_profiles_for_netd()
            );
            start_netd_engine!(
                "sing-box-lx vpn",
                "sing-box-lx: ошибка запуска, запуск продолжен",
                singbox_lx::start_profiles_for_netd()
            );
            start_netd_engine!(
                "hysteria2 vpn",
                "hysteria2: ошибка запуска, запуск продолжен",
                hysteria2::start_profiles_for_netd()
            );
            start_netd_engine!(
                "urnetwork tun2socks",
                "URnetwork: ошибка запуска VPN, запуск продолжен",
                urnetwork::start_netd_profile_for_tun2socks()
            );
            let apply_started = Instant::now();
            let netd_result = crate::network::vpn::netd::start_profiles(vpn_profiles);
            log::info!(
                "startup stage=vpn-netd-apply elapsed_ms={} ok={}",
                apply_started.elapsed().as_millis(),
                netd_result.is_ok(),
            );
            if let Err(e) = netd_result {
                log::warn!("vpn_netd apply failed, continuing: {e:#}");
                mark_start_partial();
                if vpn_expected {
                    crate::logging::user_warn("VPN/netd: ошибка применения, запуск продолжен");
                }
            }

            // Same four supported engines as before; the identical error arms are now shared.
            let vpn_tether_starters: [(ProgramId, fn(&str) -> Result<Option<crate::network::vpn::tether::VpnTetherProfile>>); 4] = [
                (ProgramId::OpenVpn, openvpn::start_profile_for_hotspot_vpn),
                (ProgramId::AmneziaWg, amneziawg::start_profile_for_hotspot_vpn),
                (ProgramId::Mihomo, mihomo::start_profile_for_hotspot_vpn),
                (ProgramId::Mieru, mieru::start_profile_for_hotspot_vpn),
            ];
            let vpn_tether_profile = match hotspot_vpn_selection.as_ref().map(|(p, n)| (p.as_str(), n.as_str())) {
                Some((program_name, profile)) => match ProgramId::parse(program_name)
                    .and_then(|program_id| vpn_tether_starters.iter().find(|(id, _)| *id == program_id))
                {
                    Some((_, start_profile)) => match start_profile(profile) {
                        Ok(item) => item,
                        Err(e) => { log::warn!("vpn_tether {program_name} startup failed, continuing: {e:#}"); mark_start_partial(); None }
                    },
                    None => {
                        log::warn!("vpn_tether unsupported selection program={} profile={}", program_name, profile);
                        None
                    }
                },
                None => None,
            };
            if let Err(e) = crate::network::vpn::tether::sync(vpn_tether_profile) {
                log::warn!("vpn_tether apply failed, continuing: {e:#}");
                mark_start_partial();
                if hotspot_vpn_selection.is_some() {
                    crate::logging::user_warn("VPN-раздача: ошибка применения, запуск продолжен");
                }
            }
        }
        Err(e) => {
            log::warn!("vpn profile claim conflict, skipping VPN/netd profiles and continuing: {e:#}");
            mark_start_partial();
            if vpn_expected {
                crate::logging::user_warn("VPN/netd: конфликт профилей, запуск продолжен");
            }
            let _ = crate::network::vpn::tether::sync(None);
        }
    }

    // Tor (single socks5 service + t2s)
    start_best_effort(ProgramId::Tor.canonical(), tor::start_if_enabled);

    // Opera-proxy pipeline (may use local dnscrypt port if running).
    // Start it last to avoid interfering with other startup logic.
    start_best_effort(ProgramId::OperaProxy.canonical(), || {
        operaproxy::start_if_enabled_with_settings(runtime_plan.api_settings())
    });

    // URnetwork (local proxy-socks + optional provider, routed via t2s)
    start_best_effort(ProgramId::Urnetwork.canonical(), || {
        urnetwork::start_if_enabled()
    });

    crate::features::captive_portal::sync_from_settings_best_effort();



// Post-start sanity check:
// The Android app infers "running" from dpitunnel/byedpi/zapret/zapret2/opera-proxy.
// If none of these are running after startup, treat it as a failed start:
// log an error and stop everything (return to OFF state).
if !any_main_service_running(&runtime_plan) {
    if !components::missing_component_reported() {
        crate::logging::user_error("Ошибка запуска: проверьте настройки");
    }
    log::error!("startup sanity check failed: no main services are running after start");

    // Persist enabled=false so reboot won't autostart a broken config.
    let mut st = settings::read_start_settings().unwrap_or_default();
    st.enabled = false;
    let _ = settings::write_start_settings(&st);

    // Stop services and restore baseline iptables; always restore captive portal settings.
    crate::runtime::state::clear();
    let stop_res = stop::stop_services();
    crate::runtime::refresh::clear_routing_cache();
    crate::runtime::apply::clear();
    crate::runtime::state::clear();
    let _ = shell::ok_sh(
        "settings delete global captive_portal_detection_enabled; \
         settings delete global captive_portal_server; \
         settings delete global captive_portal_mode",
    );
    if let Err(e) = stop_res {
        log::warn!("stop after failed start returned error: {e:#}");
    }

    anyhow::bail!("no main services started");
}

    let proxyinfo_enabled = crate::features::proxyinfo::load_enabled_json()
        .map(|v| v.is_enabled())
        .unwrap_or(false);
    if proxyinfo_enabled {
        crate::logging::user_info("Настройка защиты");
    }
    log::info!("startup: applying proxyinfo");
    let proxyinfo_active = match crate::features::proxyinfo::refresh_runtime(true) {
        Ok(active) => {
            log::info!("startup: proxyinfo applied active={active}");
            if active {
                crate::logging::user_info("proxyInfo: защита применена");
            } else if proxyinfo_enabled {
                crate::logging::user_warn("proxyInfo: защита не активировалась");
            }
            active
        }
        Err(e) => {
            log::warn!("proxyInfo apply failed after start: {e:#}");
            crate::logging::user_warn("proxyInfo: не удалось применить защиту");
            false
        }
    };

    let blockedquic_enabled = crate::features::blockedquic::load_enabled_json()
        .map(|v| v.is_enabled())
        .unwrap_or(false);
    if blockedquic_enabled {
        crate::logging::user_info("Применение BlockedQUIC");
    }
    log::info!("startup: applying blockedquic");
    match crate::features::blockedquic::refresh_runtime(true) {
        Ok(active) => {
            log::info!("startup: blockedquic applied active={active}");
            if active {
                crate::logging::user_info("BlockedQUIC: правила применены");
            } else if blockedquic_enabled {
                crate::logging::user_warn("BlockedQUIC: не активирован после запуска");
            }
        }
        Err(e) => {
            log::warn!("blockedquic apply failed after start: {e:#}");
            crate::logging::user_warn("BlockedQUIC: ошибка применения");
        }
    }

    if proxyinfo_active {
        log::info!("startup: starting proxyinfo scan detector");
        crate::features::scan_detector::start();
    }

    final_sync_runtime_settings_best_effort("startup finalization");

    crate::logging::user_info("Запуск завершён");
    if let Err(e) = crate::runtime::state::write_running(last_start_partial(), false) {
        log::warn!("failed to write runtime state marker: {e:#}");
    }

    Ok(())
}


fn final_sync_runtime_settings_best_effort(context: &str) {
    log::info!("runtime: final settings sync ({})", context);
    crate::platform::android::sysctl::sync_ipv4_forward_from_settings_best_effort();
}

/// Stop all services and restore baseline iptables.
pub fn stop_full() -> Result<()> {
    crate::logging::user_info("Остановка: начало");
    // Temporary Permissive while we touch iptables. Keep stop best-effort even if
    // SELinux cannot be toggled on a specific firmware.
    let _selinux = match SelinuxGuard::enter_permissive_if_enforcing() {
        Ok(g) => Some(g),
        Err(e) => {
            log::warn!("stop: SELinux guard failed, continuing: {e:#}");
            None
        }
    };

    // Stop services first, but always try to restore captive portal settings even
    // if the stop sequence partially fails.
    let stop_res = stop::stop_services();
    crate::runtime::refresh::clear_routing_cache();
    crate::runtime::state::clear();
    let _ = shell::ok_sh(
        "settings delete global captive_portal_detection_enabled; \
         settings delete global captive_portal_server; \
         settings delete global captive_portal_mode",
    );
    if let Err(e) = stop_res {
        log::warn!("stop_services partially failed, continuing cleanup: {e:#}");
    }
    crate::runtime::state::clear();
    crate::logging::user_info("Остановка завершена");
    Ok(())
}



fn can_adopt_existing_runtime() -> bool {
    let marker = match crate::runtime::state::read() {
        Ok(Some(st)) => st,
        Ok(None) => {
            log::info!("runtime adoption: no runtime state marker");
            return false;
        }
        Err(e) => {
            log::warn!("runtime adoption: failed to read runtime state marker: {e:#}");
            return false;
        }
    };

    if marker.state != "running" {
        log::info!("runtime adoption: marker state is not running: {}", marker.state);
        return false;
    }

    if !actual_runtime_has_services() {
        log::info!("runtime adoption: no active services detected");
        return false;
    }

    if !enabled_runtime_processes_look_complete() {
        log::info!("runtime adoption: at least one enabled service/profile is not running");
        return false;
    }

    let vpn_expected = openvpn::has_profiles_requiring_netd()
        || amneziawg::has_profiles_requiring_netd()
        || tun2socks::has_enabled_profiles()
        || myvpn::has_enabled_profiles()
        || mihomo::has_profiles_requiring_netd()
        || mieru::has_profiles_requiring_netd()
        || singbox::has_enabled_vpn_profiles()
        || singbox_lx::has_enabled_vpn_profiles()
        || hysteria2::has_enabled_vpn_profiles();
    if vpn_expected && !crate::network::vpn::netd::applied_snapshot_path().is_file() {
        log::info!("runtime adoption: VPN profiles are expected but vpn_netd/applied.json is missing");
        return false;
    }

    let api_settings = settings::load_api_settings().unwrap_or_default();
    if api_settings.hotspot_vpn_selection().is_some() && !crate::network::vpn::tether::applied_state_path().is_file() {
        log::info!("runtime adoption: hotspot VPN tether is expected but vpn_tether/applied.json is missing");
        return false;
    }

    if runtime_uses_iptables_paths() && !iptables_runtime_anchors_present() {
        log::info!("runtime adoption: iptables runtime anchors are missing");
        return false;
    }

    log::info!(
        "runtime adoption: existing runtime accepted old_daemon_pid={} partial={} adopted={}",
        marker.daemon_pid,
        marker.partial,
        marker.adopted
    );
    true
}

fn enabled_runtime_processes_look_complete() -> bool {
    let Ok(r) = stats::collect_status() else {
        return false;
    };

    let mut expected_any = false;

    macro_rules! require_profile_program {
        ($program:expr, $count:expr) => {{
            let program_id: ProgramId = $program;
            if active_profiles_enabled(program_id) {
                expected_any = true;
                if $count == 0 {
                    log::info!(
                        "runtime adoption: enabled {program} profiles exist but process count is 0",
                        program = program_id.canonical(),
                    );
                    return false;
                }
            }
        }};
    }

    require_profile_program!(ProgramId::Nfqws, r.zapret.count);
    require_profile_program!(ProgramId::Nfqws2, r.zapret2.count);
    require_profile_program!(ProgramId::ByeDpi, r.byedpi.count);
    require_profile_program!(ProgramId::DpiTunnel, r.dpitunnel.count);
    require_profile_program!(ProgramId::SingBox, r.sing_box.count);
    if singbox_lx::is_installed() {
        require_profile_program!(ProgramId::SingBoxLx, r.sing_box_lx.count);
    }
    require_profile_program!(ProgramId::Hysteria2, r.hysteria2.count);
    require_profile_program!(ProgramId::WireProxy, r.wireproxy.count);
    require_profile_program!(ProgramId::MyProxy, r.myproxy.count);
    require_profile_program!(ProgramId::MyProgram, r.myprogram.count);
    require_profile_program!(ProgramId::OpenVpn, r.openvpn.count);
    require_profile_program!(ProgramId::AmneziaWg, r.amneziawg.count);
    require_profile_program!(ProgramId::Tun2Socks, r.tun2socks.count);
    require_profile_program!(ProgramId::Mihomo, r.mihomo.count);
    require_profile_program!(ProgramId::Mieru, r.mieru.count);

    if myvpn::has_enabled_profiles() {
        expected_any = true;
        if !vpn_netd_has_applied_owner(ProgramId::MyVpn) {
            log::info!("runtime adoption: enabled myvpn profiles exist but vpn_netd snapshot has no myvpn owner");
            return false;
        }
    }

    if singbox::has_enabled_vpn_profiles() {
        expected_any = true;
        if !vpn_netd_has_applied_owner(ProgramId::SingBox) {
            log::info!("runtime adoption: enabled sing-box VPN profiles exist but vpn_netd snapshot has no singbox owner");
            return false;
        }
    }

    if singbox_lx::has_enabled_vpn_profiles() {
        expected_any = true;
        if !vpn_netd_has_applied_owner(ProgramId::SingBoxLx) {
            log::info!("runtime adoption: enabled sing-box-lx VPN profiles exist but vpn_netd snapshot has no singbox-lx owner");
            return false;
        }
    }

    if hysteria2::has_enabled_vpn_profiles() {
        expected_any = true;
        if !vpn_netd_has_applied_owner(ProgramId::Hysteria2) {
            log::info!("runtime adoption: enabled hysteria2 VPN profiles exist but vpn_netd snapshot has no hysteria2 owner");
            return false;
        }
    }

    if tor_enabled() {
        expected_any = true;
        if r.tor.count == 0 {
            log::info!("runtime adoption: tor is enabled but process count is 0");
            return false;
        }
    }

    if dnscrypt_enabled() {
        expected_any = true;
        if r.dnscrypt.count == 0 {
            log::info!("runtime adoption: dnscrypt is enabled but process count is 0");
            return false;
        }
    }

    if operaproxy_enabled() {
        expected_any = true;
        if r.opera.opera.count == 0 {
            log::info!("runtime adoption: operaproxy is enabled but process count is 0");
            return false;
        }
    }

    if urnetwork_enabled() && urnetwork::auth::is_authorized() {
        expected_any = true;
        if !urnetwork::is_running() {
            log::info!("runtime adoption: urnetwork is enabled but process count is 0");
            return false;
        }
    } else if urnetwork::is_installed() && urnetwork::is_running() {
        log::info!("runtime adoption: refusing to adopt URnetwork without enabled authorization");
        return false;
    }

    if tgwsproxy_enabled() {
        expected_any = true;
        if !tgwsproxy::is_running() {
            log::info!("runtime adoption: tgwsproxy is enabled but process count is 0");
            return false;
        }
    }

    expected_any
}

fn active_profiles_enabled(id: ProgramId) -> bool {
    let path = program::state_path(id);
    let Ok(raw) = std::fs::read_to_string(path) else { return false; };
    let Ok(v) = serde_json::from_str::<serde_json::Value>(&raw) else { return false; };
    v.get("profiles")
        .and_then(|p| p.as_object())
        .map(|m| {
            m.values().any(|st| crate::common::fs::json::json_enabled(st.get("enabled")))
        })
        .unwrap_or(false)
}

fn simple_enabled_json(id: ProgramId) -> bool {
    let path = program::state_path(id);
    let Ok(raw) = std::fs::read_to_string(path) else { return false; };
    let Ok(v) = serde_json::from_str::<serde_json::Value>(&raw) else { return false; };
    crate::common::fs::json::json_enabled(v.get("enabled"))
}

fn dnscrypt_enabled() -> bool {
    simple_enabled_json(ProgramId::DnsCrypt)
}

fn operaproxy_enabled() -> bool {
    simple_enabled_json(ProgramId::OperaProxy)
}

fn urnetwork_enabled() -> bool {
    simple_enabled_json(ProgramId::Urnetwork)
}

fn tgwsproxy_enabled() -> bool {
    tgwsproxy::load_effective_enabled().map(|v| v.enabled).unwrap_or(false)
}

fn tor_enabled() -> bool {
    simple_enabled_json(ProgramId::Tor)
}


fn actual_runtime_has_services() -> bool {
    if let Ok(r) = stats::collect_status() {
        if r.zapret.count > 0
            || r.zapret2.count > 0
            || r.byedpi.count > 0
            || r.dpitunnel.count > 0
            || r.sing_box.count > 0
            || r.sing_box_lx.count > 0
            || r.hysteria2.count > 0
            || r.wireproxy.count > 0
            || r.myproxy.count > 0
            || r.myprogram.count > 0
            || r.tor.count > 0
            || r.opera.opera.count > 0
            || r.urnetwork.count > 0
            || r.dnscrypt.count > 0
            || r.openvpn.count > 0
            || r.amneziawg.count > 0
            || r.tun2socks.count > 0
            || r.mihomo.count > 0
            || r.mieru.count > 0
        {
            return true;
        }
    }

    openvpn::is_running()
        || amneziawg::is_running()
        || tun2socks::is_running()
        || mihomo::is_running()
        || mieru::is_running()
        || hysteria2::is_running()
        || singbox_lx::is_running()
        || vpn_netd_has_applied_owner(ProgramId::MyVpn)
        || vpn_netd_has_applied_owner(ProgramId::Hysteria2)
}

fn runtime_uses_iptables_paths() -> bool {
    let app_routing = (operaproxy_enabled() && operaproxy_has_routed_app_outputs())
        || profile_program_has_routed_app_outputs(ProgramId::WireProxy)
        || profile_program_has_routed_app_outputs(ProgramId::SingBox)
        || profile_program_has_routed_app_outputs(ProgramId::SingBoxLx)
        || profile_program_has_routed_app_outputs(ProgramId::Hysteria2)
        || (tor_enabled() && tor_has_routed_app_outputs())
        || (urnetwork_enabled() && urnetwork::auth::is_authorized() && urnetwork_has_routed_app_outputs());

    match stats::collect_status() {
        Ok(r) => {
            // sing-box / wireproxy / operaproxy / tor can run in marker-only
            // server mode without t2s app routing and without NAT_DPI/MANGLE_APP
            // anchors. Only require those anchors when their resolved UID output
            // files contain real app routes. Hotspot-only PREROUTING is not this
            // OUTPUT/MANGLE anchor path.
            r.zapret.count > 0
                || r.zapret2.count > 0
                || r.byedpi.count > 0
                || r.dpitunnel.count > 0
                || r.myproxy.count > 0
                || r.myprogram.count > 0
                || r.dnscrypt.count > 0
                || app_routing
        }
        Err(_) => app_routing,
    }
}

fn urnetwork_has_routed_app_outputs() -> bool {
    let root = program::working_program_root(ProgramId::Urnetwork).join("app/out");
    ["user_program", "mobile_program", "wifi_program"]
        .iter()
        .any(|f| count_valid_uid_pairs_runtime(&root.join(f)) > 0)
}

fn tor_has_routed_app_outputs() -> bool {
    count_valid_uid_pairs_runtime(&settings::tor_out_program_path()) > 0
}

fn operaproxy_has_routed_app_outputs() -> bool {
    let root = program::working_program_root(ProgramId::OperaProxy);
    [
        root.join("app/out/user_program"),
        root.join("app/out/mobile_program"),
        root.join("app/out/wifi_program"),
    ]
    .iter()
    .any(|p| count_valid_uid_pairs_runtime(p) > 0)
}

fn profile_program_has_routed_app_outputs(id: ProgramId) -> bool {
    let active_path = program::state_path(id);
    let Ok(raw) = std::fs::read_to_string(active_path) else { return false; };
    let Ok(v) = serde_json::from_str::<serde_json::Value>(&raw) else { return false; };
    let Some(profiles) = v.get("profiles").and_then(|p| p.as_object()) else { return false; };

    profiles.iter().any(|(name, st)| {
        profile_state_enabled(st)
            && count_valid_uid_pairs_runtime(
                &program::profile_root(id, name)
                    .unwrap_or_else(|| program::working_program_root(id).join("profile").join(name))
                    .join("app/out/user_program"),
            ) > 0
    })
}

fn profile_state_enabled(st: &serde_json::Value) -> bool {
    crate::common::fs::json::json_enabled(st.get("enabled"))
}

fn count_valid_uid_pairs_runtime(path: &Path) -> usize {
    let Ok(raw) = std::fs::read_to_string(path) else { return 0; };
    raw.lines()
        .filter(|line| {
            let line = line.trim();
            if line.is_empty() || line.starts_with('#') {
                return false;
            }
            line.split_once('=')
                .map(|(_, uid_s)| {
                    let uid_s = uid_s.trim();
                    !uid_s.is_empty() && uid_s.chars().all(|c| c.is_ascii_digit())
                })
                .unwrap_or(false)
        })
        .count()
}

fn iptables_runtime_anchors_present() -> bool {
    let nat = shell::run_timeout(
        "iptables",
        &["-t", "nat", "-C", "OUTPUT", "-j", "NAT_DPI"],
        shell::Capture::None,
        Duration::from_secs(3),
    )
    .map(|(code, _)| code == 0)
    .unwrap_or(false);

    let mangle = shell::run_timeout(
        "iptables",
        &["-t", "mangle", "-C", "OUTPUT", "-j", "MANGLE_APP"],
        shell::Capture::None,
        Duration::from_secs(3),
    )
    .map(|(code, _)| code == 0)
    .unwrap_or(false);

    nat || mangle
}

fn wait_android_runtime_ready_best_effort() {
    // Android can report sys.boot_completed before package manager/netd are fully
    // responsive, especially on cold boot. Keep this guard soft: probe both
    // services immediately and only wait when they are not ready yet.
    log::info!("boot guard: probing package-manager and netd after sys.boot_completed");

    let package_manager = thread::spawn(|| {
        wait_shell_probe_ready(
            "package-manager",
            &[
                "cmd package list packages >/dev/null 2>&1",
                "pm list packages >/dev/null 2>&1",
            ],
            Duration::from_secs(20),
            Duration::from_millis(500),
            Duration::from_secs(5),
        )
    });

    let netd = thread::spawn(|| {
        wait_shell_probe_ready(
            "netd",
            &["ndc network list >/dev/null 2>&1"],
            Duration::from_secs(20),
            Duration::from_millis(500),
            Duration::from_secs(5),
        )
    });

    if !join_boot_probe("package-manager", package_manager) {
        mark_start_partial();
    }
    if !join_boot_probe("netd", netd) {
        mark_start_partial();
    }
}

fn join_boot_probe(name: &str, handle: thread::JoinHandle<bool>) -> bool {
    match handle.join() {
        Ok(ready) => ready,
        Err(_) => {
            log::warn!("boot guard: {name} probe thread panicked; startup will continue");
            false
        }
    }
}

fn wait_shell_probe_ready(
    name: &str,
    probes: &[&str],
    max_wait: Duration,
    step: Duration,
    per_try_timeout: Duration,
) -> bool {
    let started = std::time::Instant::now();
    let mut attempt: u32 = 0;

    loop {
        attempt = attempt.saturating_add(1);
        for probe in probes {
            match shell::ok_sh_timeout(probe, per_try_timeout) {
                Ok(_) => {
                    log::info!("boot guard: {name} ready after attempt={attempt}");
                    return true;
                }
                Err(e) => {
                    log::debug!("boot guard: {name} probe failed attempt={attempt}: {probe}: {e:#}");
                }
            }
        }

        if started.elapsed() >= max_wait {
            log::warn!(
                "boot guard: {name} not ready after {:?}; startup will continue",
                max_wait
            );
            return false;
        }
        std::thread::sleep(step);
    }
}


fn start_best_effort<F>(name: &'static str, f: F)
where
    F: FnOnce() -> Result<()>,
{
    match panic::catch_unwind(AssertUnwindSafe(f)) {
        Ok(Ok(())) => log::info!("startup service={name} finished"),
        Ok(Err(e)) => {
            mark_start_partial();
            log::warn!("startup service={name} failed, continuing: {e:#}");
            let _ = components::report_missing_components(&e);
        }
        Err(_) => {
            mark_start_partial();
            log::warn!("startup service={name} panicked, continuing");
        }
    }
}

fn validate_independent_pair(
    openvpn: impl FnOnce() -> Result<()>,
    amneziawg: impl Fn() -> Result<()> + Sync,
) -> (Result<()>, Result<()>) {
    thread::scope(|scope| {
        match thread::Builder::new().spawn_scoped(scope, &amneziawg) {
            Ok(worker) => {
                let openvpn = openvpn();
                let amneziawg = worker.join().unwrap_or_else(|panic| panic::resume_unwind(panic));
                (openvpn, amneziawg)
            }
            Err(e) => {
                log::debug!("startup: parallel preflight unavailable, validating sequentially: {e}");
                (openvpn(), amneziawg())
            }
        }
    })
}

#[cfg(test)]
mod startup_preflight_tests {
    use super::*;
    use std::sync::mpsc;

    #[test]
    fn profile_preflights_overlap_and_keep_both_results_in_engine_order() {
        let (ready_tx, ready_rx) = mpsc::sync_channel(1);
        let (reply_tx, reply_rx) = mpsc::sync_channel(1);
        // The worker must be able to report readiness before the caller returns;
        // conversely the worker must not finish before the caller replies.
        let reply_rx = std::sync::Mutex::new(reply_rx);
        let wait = Duration::from_secs(3);
        let (openvpn, amneziawg) = validate_independent_pair(
            || {
                ready_rx.recv_timeout(wait)?;
                reply_tx.send(())?;
                anyhow::bail!("openvpn config error")
            },
            || {
                ready_tx.send(())?;
                reply_rx.lock().unwrap().recv_timeout(wait)?;
                anyhow::bail!("amneziawg config error")
            },
        );
        assert_eq!(openvpn.unwrap_err().to_string(), "openvpn config error");
        assert_eq!(amneziawg.unwrap_err().to_string(), "amneziawg config error");
    }
}

fn validate_backend_start_plans_best_effort(api_settings: &settings::ApiSettings) -> bool {
    let mut had_warning = false;

    // NOTE: hysteria2::validate_start_plan() is deliberately NOT listed here. It was not
    // called before this refactor either; the order remains identical.
    macro_rules! validate_engine {
        ($program_id:expr, $validate_expr:expr) => {{
            let program_id: ProgramId = $program_id;
            if let Err(e) = $validate_expr {
                had_warning = true;
                log::warn!("start plan warning: {}: {e:#}", program_id.api_id());
            }
        }};
    }

    // These validators only read or heal files within their own backend roots.
    // Keep both ahead of RuntimePlan and preserve the order of their diagnostics.
    let (openvpn_result, amneziawg_result) = validate_independent_pair(
        || openvpn::validate_start_plan_with_settings(api_settings),
        || amneziawg::validate_start_plan_with_settings(api_settings),
    );
    validate_engine!(ProgramId::OpenVpn, openvpn_result);
    validate_engine!(ProgramId::AmneziaWg, amneziawg_result);
    validate_engine!(ProgramId::Tun2Socks, tun2socks::validate_start_plan());
    validate_engine!(ProgramId::MyVpn, myvpn::validate_start_plan());
    validate_engine!(ProgramId::Mihomo, mihomo::validate_start_plan_with_settings(api_settings));
    validate_engine!(ProgramId::Mieru, mieru::validate_start_plan_with_settings(api_settings));
    validate_engine!(ProgramId::SingBox, singbox::validate_start_plan_with_settings(api_settings));
    validate_engine!(ProgramId::SingBoxLx, singbox_lx::validate_start_plan_with_settings(api_settings));
    had_warning
}
fn any_main_service_running(plan: &RuntimePlan) -> bool {
    // The Android app infers "running" from dpitunnel/byedpi/zapret/zapret2/opera-proxy.
    // However, some users intentionally run only dnscrypt. In that case, consider startup
    // successful if dnscrypt is enabled and running.
    let dnscrypt_expected = plan.dnscrypt_expected();
    let openvpn_expected = plan.sanity_backend_expected(ProgramId::OpenVpn);
    let amneziawg_expected = plan.sanity_backend_expected(ProgramId::AmneziaWg);
    let tun2socks_expected = plan.sanity_backend_expected(ProgramId::Tun2Socks);
    let myvpn_expected = plan.sanity_backend_expected(ProgramId::MyVpn);
    let mihomo_expected = plan.sanity_backend_expected(ProgramId::Mihomo);
    let mieru_expected = plan.sanity_backend_expected(ProgramId::Mieru);
    let singbox_vpn_expected = plan.sanity_backend_expected(ProgramId::SingBox);
    let singbox_lx_vpn_expected = plan.sanity_backend_expected(ProgramId::SingBoxLx);
    let hysteria2_vpn_expected = plan.sanity_backend_expected(ProgramId::Hysteria2);
    let tgwsproxy_expected = plan.tgwsproxy_expected();

    let service_running = |r: &stats::Report| -> bool {
        r.zapret.count > 0
            || r.zapret2.count > 0
            || r.byedpi.count > 0
            || r.dpitunnel.count > 0
            || r.sing_box.count > 0
            || r.sing_box_lx.count > 0
            || r.wireproxy.count > 0
            || r.myproxy.count > 0
            || r.myprogram.count > 0
            || r.tor.count > 0
            || r.opera.opera.count > 0
            || (tgwsproxy_expected && tgwsproxy::is_running())
            || r.urnetwork.count > 0
            || (dnscrypt_expected && r.dnscrypt.count > 0)
            || (openvpn_expected && openvpn::is_running())
            || (amneziawg_expected && amneziawg::is_running())
            || (tun2socks_expected && tun2socks::is_running())
            || (myvpn_expected && vpn_netd_has_applied_owner(ProgramId::MyVpn))
            || (mihomo_expected && mihomo::is_running())
            || (mieru_expected && mieru::is_running())
            || (singbox_vpn_expected && singbox::is_running() && vpn_netd_has_applied_owner(ProgramId::SingBox))
            || (singbox_lx_vpn_expected && singbox_lx::is_running() && vpn_netd_has_applied_owner(ProgramId::SingBoxLx))
            || (hysteria2_vpn_expected && hysteria2::is_running() && vpn_netd_has_applied_owner(ProgramId::Hysteria2))
    };

    // Probe only what is enabled on this device. Ids come from the registry state files and
    // the runtime plan, so a new program or a different API/canonical spelling cannot silently
    // drop a bucket. Typed ProgramId values are used instead of hand-maintained strings.
    let mut probe_ids: Vec<ProgramId> = Vec::new();
    for desc in program::PROGRAMS {
        if matches!(desc.id, ProgramId::ProxyInfo | ProgramId::BlockedQuic) {
            continue;
        }
        let enabled = match desc.state_kind {
            program::StateKind::ProfilesActive => active_profiles_enabled(desc.id),
            program::StateKind::EnabledActive | program::StateKind::EnabledJson => simple_enabled_json(desc.id),
        };
        if enabled {
            probe_ids.push(desc.id);
        }
    }
    for id in [
        ProgramId::OpenVpn,
        ProgramId::AmneziaWg,
        ProgramId::Tun2Socks,
        ProgramId::MyVpn,
        ProgramId::Mihomo,
        ProgramId::Mieru,
        ProgramId::SingBox,
        ProgramId::SingBoxLx,
        ProgramId::Hysteria2,
    ] {
        if plan.sanity_backend_expected(id) && !probe_ids.contains(&id) {
            probe_ids.push(id);
        }
    }
    if plan.dnscrypt_expected() && !probe_ids.contains(&ProgramId::DnsCrypt) {
        probe_ids.push(ProgramId::DnsCrypt);
    }
    if plan.tgwsproxy_expected() && !probe_ids.contains(&ProgramId::TgwsProxy) {
        probe_ids.push(ProgramId::TgwsProxy);
    }
    probe_ids.sort_unstable();
    probe_ids.dedup();

    if probe_ids.is_empty() {
        return stats::collect_status().map(|r| service_running(&r)).unwrap_or(false);
    }

    // Give processes a short moment to initialize; some binaries may exit immediately on bad args.
    for _ in 0..20 {
        if !probe_ids.is_empty() {
            if let Ok(r) = stats::collect_status_for(&probe_ids) {
                if service_running(&r) {
                    return true;
                }
            }
        }
        std::thread::sleep(Duration::from_millis(250));
    }

    // Final safety net: if the derived probe list missed an adopted or externally started
    // service, one full scan prevents a false "nothing is running" decision.
    if let Ok(r) = stats::collect_status() {
        if service_running(&r) {
            return true;
        }
    }
    false
}

fn truncate_profile_logs() {
    // Best effort: ignore errors. Keep zdtd.log intact; this only clears per-profile
    // process logs during a real cold/normal start.
    let _ = shell::ok_sh(
        "find /data/adb/modules/ZDT-D/working_folder -type f -path '*/log/*' -delete 2>/dev/null || true",
    );
}
fn vpn_netd_has_applied_owner(id: ProgramId) -> bool {
    crate::network::vpn::netd::read_applied_snapshot()
        .map(|s| s.profiles.iter().any(|p| p.owner_program == id.canonical()))
        .unwrap_or(false)
}

fn wait_start_group(stage_name: &str, handles: Vec<(&'static str, thread::JoinHandle<Result<()>>)>) {
    let mut failures: Vec<String> = Vec::new();

    for (name, handle) in handles {
        match handle.join() {
            Ok(Ok(())) => {
                log::info!("startup stage={stage_name} service={name} finished");
            }
            Ok(Err(e)) => {
                log::error!("startup stage={stage_name} service={name} failed: {:#}", e);
                if !components::report_missing_components(&e) {
                    crate::logging::user_warn(&format!("{name}: ошибка запуска"));
                }
                failures.push(name.to_string());
            }
            Err(_) => {
                log::error!("startup stage={stage_name} service={name} panicked");
                crate::logging::user_warn(&format!("{name}: аварийное завершение потока запуска"));
                failures.push(name.to_string());
            }
        }
    }

    if !failures.is_empty() {
        mark_start_partial();
        log::warn!(
            "startup stage={stage_name} completed with failures: {}",
            failures.join(", ")
        );
    }
}
