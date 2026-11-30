use anyhow::Result;

use crate::common::{network::stable_netid, profile::ActiveProfiles};

use super::{
    app_list_has_real_apps, generated_tun_address_for_index, is_installed, profile_root,
    read_active_profiles, read_setting, ProfileSetting, VariantSpec,
};

/// VPN expectations and claims derived from one read-only pass for a variant.
#[derive(Default)]
pub(crate) struct StartupVpnInputs {
    pub(crate) has_enabled_vpn: bool,
    pub(crate) tun_claims: Vec<(String, String)>,
    pub(crate) cidr_claims: Vec<(String, String)>,
}

pub(crate) fn startup_vpn_inputs(spec: VariantSpec) -> StartupVpnInputs {
    collect_startup_vpn_inputs(
        spec,
        || is_installed(spec),
        || read_active_profiles(spec),
        |name| read_setting(spec, name),
        |name| app_list_has_real_apps(&profile_root(spec, name).join("app/uid/user_program")),
    )
}

fn collect_startup_vpn_inputs(
    spec: VariantSpec,
    installed: impl FnOnce() -> bool,
    read_active: impl FnOnce() -> Result<ActiveProfiles>,
    mut read_profile: impl FnMut(&str) -> Result<ProfileSetting>,
    mut read_apps: impl FnMut(&str) -> Result<bool>,
) -> StartupVpnInputs {
    let mut inputs = StartupVpnInputs::default();
    if spec.optional_component && !installed() {
        return inputs;
    }
    let Ok(active) = read_active() else { return inputs };
    // The netid depends on the full sorted list, not just the profiles with claims.
    let all_names = active.profiles.keys().cloned().collect::<Vec<_>>();
    for (name, state) in active.profiles {
        if !state.enabled {
            continue;
        }
        let Ok(setting) = read_profile(&name) else { continue };
        if !setting.mode.is_vpn() {
            continue;
        }
        // Even a VPN profile with no app list is expected by the startup plan.
        inputs.has_enabled_vpn = true;
        if !read_apps(&name).unwrap_or(false) {
            continue;
        }

        let label = format!("{}/{}", spec.program_id.canonical(), name);
        inputs.tun_claims.push((label.clone(), setting.tun));
        let Ok(netid) = stable_netid(spec.netid_base, spec.netid_max, &all_names, &name) else {
            continue;
        };
        if let Ok((_, cidr, _)) = generated_tun_address_for_index(spec, netid - spec.netid_base) {
            inputs.cidr_claims.push((label, cidr));
        }
    }
    inputs
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{common::profile::ProfileState, programs::singbox::family::SingboxMode};

    fn active_profiles(entries: &[(&str, bool)]) -> ActiveProfiles {
        ActiveProfiles {
            profiles: entries
                .iter()
                .map(|&(name, enabled)| (name.to_owned(), ProfileState { enabled }))
                .collect(),
        }
    }

    fn setting(name: &str, mode: SingboxMode) -> ProfileSetting {
        ProfileSetting { mode, tun: name.to_owned(), ..ProfileSetting::default() }
    }

    #[test]
    fn startup_vpn_reads_once_and_preserves_claims() {
        for (mut spec, network) in [
            (VariantSpec::standard(), "172.31.240"),
            (VariantSpec::lx(), "172.30.240"),
        ] {
            spec.netid_max = spec.netid_base + 6;
            let active = active_profiles(&[
                ("g_outside", true),
                ("a_disabled", false),
                ("f_claim", true),
                ("b_proxy", true),
                ("e_claim", true),
                ("c_invalid", true),
                ("d_missing", true),
                ("e0_empty", true),
            ]);
            let (mut installed_checks, mut active_reads) = (0, 0);
            let (mut profile_reads, mut app_reads) = (Vec::new(), Vec::new());
            let inputs = collect_startup_vpn_inputs(
                spec,
                || {
                    installed_checks += 1;
                    true
                },
                || {
                    active_reads += 1;
                    Ok(active.clone())
                },
                |name| {
                    profile_reads.push(name.to_owned());
                    match name {
                        "b_proxy" => Ok(setting(name, SingboxMode::T2s)),
                        "c_invalid" => anyhow::bail!("invalid setting"),
                        _ => Ok(setting(name, SingboxMode::Vpn)),
                    }
                },
                |name| {
                    app_reads.push(name.to_owned());
                    match name {
                        "d_missing" => anyhow::bail!("missing app list"),
                        "e0_empty" => Ok(false),
                        _ => Ok(true),
                    }
                },
            );

            let label = |name| format!("{}/{name}", spec.program_id.canonical());
            assert!(inputs.has_enabled_vpn);
            assert_eq!(
                inputs.tun_claims,
                [
                    (label("e_claim"), "e_claim".to_owned()),
                    (label("f_claim"), "f_claim".to_owned()),
                    (label("g_outside"), "g_outside".to_owned()),
                ]
            );
            assert_eq!(
                inputs.cidr_claims,
                [
                    (label("e_claim"), format!("{network}.20/30")),
                    (label("f_claim"), format!("{network}.24/30")),
                ]
            );
            assert_eq!(active_reads, 1, "{} active reads", spec.label);
            assert_eq!(installed_checks, usize::from(spec.optional_component));
            assert_eq!(
                profile_reads,
                ["b_proxy", "c_invalid", "d_missing", "e0_empty", "e_claim", "f_claim", "g_outside"]
            );
            assert_eq!(app_reads, ["d_missing", "e0_empty", "e_claim", "f_claim", "g_outside"]);
        }
    }

    #[test]
    fn startup_vpn_remains_expected_without_apps() {
        for apps in [Some(false), None] {
            let inputs = collect_startup_vpn_inputs(
                VariantSpec::standard(),
                || panic!("standard is not optional"),
                || Ok(active_profiles(&[("vpn", true)])),
                |name| Ok(setting(name, SingboxMode::Vpn)),
                |_| apps.ok_or_else(|| anyhow::anyhow!("missing app list")),
            );
            assert!(inputs.has_enabled_vpn);
            assert!(inputs.tun_claims.is_empty());
            assert!(inputs.cidr_claims.is_empty());
        }
    }

    #[test]
    fn startup_vpn_does_not_read_profiles_when_active_is_unavailable() {
        let mut active_reads = 0;
        let inputs = collect_startup_vpn_inputs(
            VariantSpec::standard(),
            || panic!("standard is not optional"),
            || {
                active_reads += 1;
                anyhow::bail!("invalid active.json")
            },
            |_| panic!("must not read profile settings"),
            |_| panic!("must not read app lists"),
        );
        assert!(!inputs.has_enabled_vpn);
        assert!(inputs.tun_claims.is_empty());
        assert!(inputs.cidr_claims.is_empty());
        assert_eq!(active_reads, 1);
    }

    #[test]
    fn startup_vpn_skips_uninstalled_lx() {
        let mut installed_checks = 0;
        let inputs = collect_startup_vpn_inputs(
            VariantSpec::lx(),
            || {
                installed_checks += 1;
                false
            },
            || panic!("must not read active.json"),
            |_| panic!("must not read profile settings"),
            |_| panic!("must not read app lists"),
        );
        assert!(!inputs.has_enabled_vpn);
        assert!(inputs.tun_claims.is_empty());
        assert!(inputs.cidr_claims.is_empty());
        assert_eq!(installed_checks, 1);
    }
}
