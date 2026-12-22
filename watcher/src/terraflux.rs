//! Lightweight forward-compatible CBOR analyzer for TerraFlux `ArenaState` contracts.
//!
//! Decodes only the snapshot and open-block work fields required to emit high-signal
//! background alerts (heavy border attack, Relic threat, betrayal, pending Duel/Pact
//! votes, team pings/beacons, and rival Era hegemony) without depending on `freenet-core`
//! or the full TerraFlux game engine.

use std::collections::{BTreeMap, HashSet};

use serde::Deserialize;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TerraFluxRuleConfig {
    pub rule_id: String,
    pub site_name: String,
    pub open_url: String,
    pub nation_id: u8,
    pub nation_code: String,
    pub notify_defense: bool,
    pub notify_votes: bool,
    pub notify_team: bool,
    pub notify_attack: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DetectedAlert {
    pub rule_id: String,
    pub event_key: String,
    pub title: String,
    pub body: String,
    pub open_url: String,
    pub urgent: bool,
}

#[derive(Debug, Default, Deserialize)]
struct LiteArenaState {
    #[serde(default)]
    base_height: u32,
    #[serde(default)]
    base_snapshot: LiteWorldSnapshot,
    #[serde(default)]
    headers: BTreeMap<u32, ciborium::Value>,
    #[serde(default)]
    open_work: BTreeMap<u32, LiteBlockWork>,
}

#[derive(Debug, Default, Deserialize)]
struct LiteWorldSnapshot {
    #[serde(default)]
    relic: Option<LiteRelicState>,
    #[serde(default)]
    pending_duels: Vec<LitePendingDuel>,
    #[serde(default)]
    pending_pacts: Vec<LitePendingPact>,
    #[serde(default)]
    vengeances: Vec<LiteVengeance>,
    #[serde(default)]
    hegemony: Option<(u8, u8)>,
    #[serde(default)]
    active_beacons: BTreeMap<u8, (u8, u8)>,
    #[serde(default)]
    active_pings: BTreeMap<u8, LiteTacticalPing>,
}

#[derive(Debug, Default, Deserialize)]
struct LiteRelicState {
    #[serde(default)]
    holder: u8,
}

#[derive(Debug, Default, Deserialize)]
struct LitePendingDuel {
    #[serde(default)]
    proposer: u8,
    #[serde(default)]
    target: u8,
}

#[derive(Debug, Default, Deserialize)]
struct LitePendingPact {
    #[serde(default)]
    nation_a: u8,
    #[serde(default)]
    nation_b: u8,
    #[serde(default)]
    target_giant: u8,
}

#[derive(Debug, Default, Deserialize)]
struct LiteVengeance {
    #[serde(default)]
    victim: u8,
    #[serde(default)]
    betrayer: u8,
    #[serde(default)]
    expires_height: u32,
}

#[derive(Debug, Default, Deserialize)]
struct LiteTacticalPing {
    #[serde(default)]
    border: (u8, u8),
    #[serde(default)]
    kind: u8,
    #[serde(default)]
    expires_height: u32,
}

#[derive(Debug, Default, Deserialize)]
struct LiteBlockWork {
    #[serde(default)]
    buckets: BTreeMap<LitePowAction, Vec<LitePowSubmission>>,
}

#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord, Deserialize)]
enum LitePowAction {
    PassiveShield { nation: u8 },
    BorderPush { attacker: u8, defender: u8 },
    DuelPush { duel_id: u32, nation: u8 },
    ReservePush { nation: u8 },
}

#[derive(Debug, Default, Deserialize)]
struct LitePowSubmission {
    #[serde(default)]
    zero_bits: u8,
}

/// Mirrors `terraflux_common::pow::logarithmic_weight` (10 pts per base proof + bonus per extra bit).
fn proof_force(zero_bits: u8, min_zeros: u8) -> u64 {
    if zero_bits < min_zeros {
        return 0;
    }
    10u64.saturating_add(u64::from(zero_bits - min_zeros).saturating_mul(5))
}

#[derive(Debug, Default)]
pub struct TerraFluxTracker {
    initialized: bool,
    seen_keys: HashSet<String>,
}

impl TerraFluxTracker {
    pub fn evaluate_cbor(
        &mut self,
        cbor_bytes: &[u8],
        cfg: &TerraFluxRuleConfig,
    ) -> Result<Vec<DetectedAlert>, String> {
        let state: LiteArenaState = ciborium::de::from_reader(cbor_bytes)
            .map_err(|e| format!("TerraFlux CBOR decode failed: {e}"))?;
        Ok(self.evaluate_state(&state, cfg))
    }

    fn evaluate_state(
        &mut self,
        state: &LiteArenaState,
        cfg: &TerraFluxRuleConfig,
    ) -> Vec<DetectedAlert> {
        let tip_height = state
            .headers
            .keys()
            .next_back()
            .copied()
            .unwrap_or(state.base_height)
            .max(state.base_height);
        let snap = &state.base_snapshot;
        let my_id = cfg.nation_id;
        let my_label = if cfg.nation_code.is_empty() {
            format!("#{my_id}")
        } else {
            cfg.nation_code.clone()
        };
        let is_relic_holder = snap.relic.as_ref().is_some_and(|r| r.holder == my_id);

        let mut candidates: Vec<DetectedAlert> = Vec::new();

        // 1. Defense emergencies (Betrayal + Heavy incoming BorderPush)
        if cfg.notify_defense {
            for v in &snap.vengeances {
                if v.victim == my_id && v.expires_height >= tip_height {
                    candidates.push(DetectedAlert {
                        rule_id: cfg.rule_id.clone(),
                        event_key: format!("vengeance:{}:{}", v.betrayer, v.expires_height),
                        title: format!("{} — Betrayal! (+60% Vengeance)", cfg.site_name),
                        body: format!(
                            "An ally broke your Flash Pact on {my_label}. Counterattack now for +60%!"
                        ),
                        open_url: cfg.open_url.clone(),
                        urgent: true,
                    });
                }
            }

            if let Some(work) = state.open_work.get(&tip_height) {
                let mut border_forces: BTreeMap<(u8, u8), u64> = BTreeMap::new();
                for (action, subs) in &work.buckets {
                    if let LitePowAction::BorderPush { attacker, defender } = *action {
                        let min_zeros = subs.iter().map(|s| s.zero_bits).min().unwrap_or(8).min(8);
                        let sum: u64 = subs
                            .iter()
                            .map(|s| proof_force(s.zero_bits, min_zeros))
                            .sum();
                        border_forces.insert((attacker, defender), sum);
                    }
                }
                let threshold = if is_relic_holder { 15 } else { 30 };
                let mut worst: Option<(u8, u64, u64)> = None;
                for (&(att, def), &force) in &border_forces {
                    if def != my_id || att == my_id || force < threshold {
                        continue;
                    }
                    let my_counter = border_forces.get(&(my_id, att)).copied().unwrap_or(0);
                    if force >= my_counter {
                        let replace = match worst {
                            None => true,
                            Some((_, best_force, _)) => force > best_force,
                        };
                        if replace {
                            worst = Some((att, force, my_counter));
                        }
                    }
                }
                if let Some((enemy, force, counter)) = worst {
                    let title = if is_relic_holder {
                        format!("{} — Relic Threatened ({my_label})!", cfg.site_name)
                    } else {
                        format!("{} — Heavy Attack on {my_label}!", cfg.site_name)
                    };
                    candidates.push(DetectedAlert {
                        rule_id: cfg.rule_id.clone(),
                        event_key: format!("atk:{tip_height}:{enemy}->{my_id}"),
                        title,
                        body: format!(
                            "Incoming push ({force} force vs {counter} defense) in Epoch #{tip_height}. Tap to defend!"
                        ),
                        open_url: cfg.open_url.clone(),
                        urgent: true,
                    });
                }
            }
        }

        // 2. Urgent Votes (0 PoW needed)
        if cfg.notify_votes {
            for p in &snap.pending_duels {
                if p.target == my_id {
                    candidates.push(DetectedAlert {
                        rule_id: cfg.rule_id.clone(),
                        event_key: format!("p_duel:{tip_height}:{}", p.proposer),
                        title: format!("{} — Incoming Duel Vote ({my_label})", cfg.site_name),
                        body: "A rival challenged your flag to a 1v1 Fracture Duel. Tap to Accept or Veto (0 PoW).".to_owned(),
                        open_url: cfg.open_url.clone(),
                        urgent: false,
                    });
                }
            }
            for p in &snap.pending_pacts {
                if p.nation_b == my_id {
                    candidates.push(DetectedAlert {
                        rule_id: cfg.rule_id.clone(),
                        event_key: format!("p_pact:{tip_height}:{}:{}", p.nation_a, p.target_giant),
                        title: format!("{} — Flash Pact Proposal ({my_label})", cfg.site_name),
                        body: "An ally proposed a Flash Pact against a giant. Tap to Vote (0 PoW)."
                            .to_owned(),
                        open_url: cfg.open_url.clone(),
                        urgent: false,
                    });
                }
            }
        }

        // 3. Team Calls (Tactical Ping / Assault Beacon)
        if cfg.notify_team {
            if let Some(pg) = snap.active_pings.get(&my_id) {
                let is_def = pg.kind == 0;
                candidates.push(DetectedAlert {
                    rule_id: cfg.rule_id.clone(),
                    event_key: format!(
                        "ping:{}:{}-{}:{}",
                        pg.expires_height, pg.border.0, pg.border.1, pg.kind
                    ),
                    title: if is_def {
                        format!("{} — Team Call: Defend ({my_label})!", cfg.site_name)
                    } else {
                        format!("{} — Team Call: Attack ({my_label})!", cfg.site_name)
                    },
                    body: "Teammates pinged a priority border. Join for Team Combo!".to_owned(),
                    open_url: cfg.open_url.clone(),
                    urgent: is_def,
                });
            }
            if let Some(&(a, b)) = snap.active_beacons.get(&my_id) {
                candidates.push(DetectedAlert {
                    rule_id: cfg.rule_id.clone(),
                    event_key: format!("beacon:{tip_height}:{a}-{b}"),
                    title: format!("{} — Assault Beacon Lit ({my_label})", cfg.site_name),
                    body: "Your flag voted a +30% Assault Beacon on a priority border.".to_owned(),
                    open_url: cfg.open_url.clone(),
                    urgent: false,
                });
            }
        }

        // 4. Attack Opportunity / Rival Era Hegemony
        if cfg.notify_attack
            && let Some((leader, streak)) = snap.hegemony
            && leader != my_id
            && streak >= 2
        {
            candidates.push(DetectedAlert {
                rule_id: cfg.rule_id.clone(),
                event_key: format!("heg:{tip_height}:{leader}"),
                title: format!("{} — Rival Near Era Victory!", cfg.site_name),
                body: format!(
                    "Rival holds 50%+ dominance (streak {streak}) in Epoch #{tip_height}. Tap to stop the Era Crown!"
                ),
                open_url: cfg.open_url.clone(),
                urgent: true,
            });
        }

        // Seed existing keys silently on first snapshot so enabling watcher doesn't fire old alerts.
        if !self.initialized {
            self.initialized = true;
            for c in candidates {
                self.seen_keys.insert(c.event_key);
            }
            return Vec::new();
        }

        let mut fresh = Vec::new();
        for c in candidates {
            if self.seen_keys.insert(c.event_key.clone()) {
                fresh.push(c);
            }
        }
        if self.seen_keys.len() > 256 {
            self.seen_keys.clear();
            for c in &fresh {
                self.seen_keys.insert(c.event_key.clone());
            }
        }
        fresh
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde::Serialize;

    #[derive(Serialize)]
    struct TestArenaState {
        base_height: u32,
        base_snapshot: TestSnapshot,
        open_work: BTreeMap<u32, TestBlockWork>,
    }

    #[derive(Default, Serialize)]
    struct TestSnapshot {
        relic: Option<TestRelic>,
        pending_duels: Vec<TestPendingDuel>,
        pending_pacts: Vec<TestPendingPact>,
        vengeances: Vec<TestVengeance>,
        hegemony: Option<(u8, u8)>,
        active_beacons: BTreeMap<u8, (u8, u8)>,
        active_pings: BTreeMap<u8, TestPing>,
    }

    #[derive(Serialize)]
    struct TestRelic {
        holder: u8,
    }

    #[derive(Serialize)]
    struct TestPendingDuel {
        proposer: u8,
        target: u8,
    }

    #[derive(Serialize)]
    struct TestPendingPact {
        nation_a: u8,
        nation_b: u8,
        target_giant: u8,
    }

    #[derive(Serialize)]
    struct TestVengeance {
        victim: u8,
        betrayer: u8,
        expires_height: u32,
    }

    #[derive(Serialize)]
    struct TestPing {
        border: (u8, u8),
        kind: u8,
        expires_height: u32,
    }

    #[derive(Default, Serialize)]
    struct TestBlockWork {
        buckets: BTreeMap<TestPowAction, Vec<TestSub>>,
    }

    #[derive(Clone, PartialEq, Eq, PartialOrd, Ord, Serialize)]
    enum TestPowAction {
        BorderPush { attacker: u8, defender: u8 },
    }

    #[derive(Serialize)]
    struct TestSub {
        zero_bits: u8,
    }

    fn encode_cbor<T: Serialize>(v: &T) -> Vec<u8> {
        let mut out = Vec::new();
        ciborium::ser::into_writer(v, &mut out).expect("cbor encode");
        out
    }

    fn sample_cfg() -> TerraFluxRuleConfig {
        TerraFluxRuleConfig {
            rule_id: "tf-1".to_owned(),
            site_name: "TerraFlux".to_owned(),
            open_url: "http://127.0.0.1:7509/v1/contract/web/demo/#flag=IT".to_owned(),
            nation_id: 5,
            nation_code: "IT".to_owned(),
            notify_defense: true,
            notify_votes: true,
            notify_team: true,
            notify_attack: true,
        }
    }

    #[test]
    fn terraflux_detector_fires_on_heavy_attack_and_relic_and_ignores_small_poke() {
        let cfg = sample_cfg();
        let mut tracker = TerraFluxTracker::default();

        // 1. Initial calm snapshot seeds tracker silently
        let calm = TestArenaState {
            base_height: 10,
            base_snapshot: TestSnapshot::default(),
            open_work: BTreeMap::new(),
        };
        assert!(
            tracker
                .evaluate_cbor(&encode_cbor(&calm), &cfg)
                .unwrap()
                .is_empty()
        );

        // 2. Small poke (10 force < 30 threshold) must NOT fire
        let mut poke_work = TestBlockWork::default();
        poke_work.buckets.insert(
            TestPowAction::BorderPush {
                attacker: 2,
                defender: 5,
            },
            vec![TestSub { zero_bits: 8 }],
        );
        let poke = TestArenaState {
            base_height: 10,
            base_snapshot: TestSnapshot::default(),
            open_work: BTreeMap::from([(10, poke_work)]),
        };
        assert!(
            tracker
                .evaluate_cbor(&encode_cbor(&poke), &cfg)
                .unwrap()
                .is_empty()
        );

        // 3. Heavy attack (30 force >= 30) fires urgent defense alert once (deduped on repeat)
        let mut heavy_work = TestBlockWork::default();
        heavy_work.buckets.insert(
            TestPowAction::BorderPush {
                attacker: 2,
                defender: 5,
            },
            vec![
                TestSub { zero_bits: 8 },
                TestSub { zero_bits: 8 },
                TestSub { zero_bits: 8 },
            ],
        );
        let heavy = TestArenaState {
            base_height: 10,
            base_snapshot: TestSnapshot::default(),
            open_work: BTreeMap::from([(10, heavy_work)]),
        };
        let alerts = tracker.evaluate_cbor(&encode_cbor(&heavy), &cfg).unwrap();
        assert_eq!(alerts.len(), 1);
        assert!(alerts[0].urgent);
        assert!(alerts[0].title.contains("Heavy Attack"));
        // Repeat snapshot in same epoch is deduped
        assert!(
            tracker
                .evaluate_cbor(&encode_cbor(&heavy), &cfg)
                .unwrap()
                .is_empty()
        );

        // 4. Holding Relic lowers threshold to 15 in next epoch!
        let mut relic_work = TestBlockWork::default();
        relic_work.buckets.insert(
            TestPowAction::BorderPush {
                attacker: 3,
                defender: 5,
            },
            vec![TestSub { zero_bits: 9 }], // 15 force
        );
        let relic_state = TestArenaState {
            base_height: 11,
            base_snapshot: TestSnapshot {
                relic: Some(TestRelic { holder: 5 }),
                ..Default::default()
            },
            open_work: BTreeMap::from([(11, relic_work)]),
        };
        let relic_alerts = tracker
            .evaluate_cbor(&encode_cbor(&relic_state), &cfg)
            .unwrap();
        assert_eq!(relic_alerts.len(), 1);
        assert!(relic_alerts[0].title.contains("Relic Threatened"));
    }

    #[test]
    fn terraflux_detector_fires_on_betrayal_duel_pact_and_ping() {
        let cfg = sample_cfg();
        let mut tracker = TerraFluxTracker::default();
        let init = TestArenaState {
            base_height: 1,
            base_snapshot: TestSnapshot::default(),
            open_work: BTreeMap::new(),
        };
        let _ = tracker.evaluate_cbor(&encode_cbor(&init), &cfg).unwrap();

        let multi = TestArenaState {
            base_height: 2,
            base_snapshot: TestSnapshot {
                vengeances: vec![TestVengeance {
                    victim: 5,
                    betrayer: 9,
                    expires_height: 4,
                }],
                pending_duels: vec![TestPendingDuel {
                    proposer: 4,
                    target: 5,
                }],
                pending_pacts: vec![TestPendingPact {
                    nation_a: 1,
                    nation_b: 5,
                    target_giant: 8,
                }],
                active_pings: BTreeMap::from([(
                    5,
                    TestPing {
                        border: (5, 9),
                        kind: 0,
                        expires_height: 3,
                    },
                )]),
                ..Default::default()
            },
            open_work: BTreeMap::new(),
        };
        let alerts = tracker.evaluate_cbor(&encode_cbor(&multi), &cfg).unwrap();
        assert_eq!(alerts.len(), 4);
        assert!(alerts.iter().any(|a| a.title.contains("Betrayal")));
        assert!(alerts.iter().any(|a| a.title.contains("Duel Vote")));
        assert!(alerts.iter().any(|a| a.title.contains("Flash Pact")));
        assert!(alerts.iter().any(|a| a.title.contains("Defend")));
    }
}
