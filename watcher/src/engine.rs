//! Background Freenet WebSocket contract watcher for Android native dApp alerts.

use std::collections::{HashMap, VecDeque};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

use freenet_stdlib::client_api::{
    ClientRequest, ContractRequest, ContractResponse, HostResponse, WebApi,
};
use freenet_stdlib::prelude::ContractInstanceId;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use tokio::sync::watch;
use tokio_tungstenite::connect_async;

use crate::terraflux::{DetectedAlert, TerraFluxRuleConfig, TerraFluxTracker};

const MAX_PENDING_ALERTS: usize = 64;
const RECONNECT_MIN_DELAY: Duration = Duration::from_secs(3);
const RECONNECT_MAX_DELAY: Duration = Duration::from_secs(30);

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WatcherConfig {
    pub websocket_port: u16,
    #[serde(default)]
    pub rules: Vec<WatchRule>,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WatchRule {
    pub id: String,
    pub name: String,
    pub url: String,
    pub contract_id: String,
    #[serde(default = "default_mode")]
    pub mode: String, // "generic" | "terraflux"
    #[serde(default = "default_true")]
    pub enabled: bool,
    #[serde(default = "default_cooldown")]
    pub cooldown_seconds: u64,
    #[serde(default)]
    pub nation_id: u8,
    #[serde(default)]
    pub nation_code: String,
    #[serde(default = "default_true")]
    pub notify_defense: bool,
    #[serde(default = "default_true")]
    pub notify_votes: bool,
    #[serde(default = "default_true")]
    pub notify_team: bool,
    #[serde(default)]
    pub notify_attack: bool,
}

fn default_mode() -> String {
    "generic".to_owned()
}

fn default_true() -> bool {
    true
}

fn default_cooldown() -> u64 {
    600
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AlertDto {
    pub rule_id: String,
    pub event_key: String,
    pub title: String,
    pub body: String,
    pub open_url: String,
    pub urgent: bool,
}

impl From<DetectedAlert> for AlertDto {
    fn from(a: DetectedAlert) -> Self {
        Self {
            rule_id: a.rule_id,
            event_key: a.event_key,
            title: a.title,
            body: a.body,
            open_url: a.open_url,
            urgent: a.urgent,
        }
    }
}

#[derive(Debug, Clone, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WatcherStatusDto {
    pub running: bool,
    pub connected: bool,
    pub watched_count: usize,
    pub last_error: Option<String>,
}

#[derive(Debug, Default)]
struct GenericTracker {
    initialized: bool,
    last_hash: [u8; 32],
    last_notified_at: Option<Instant>,
}

impl GenericTracker {
    fn evaluate(&mut self, payload: &[u8], rule: &WatchRule, now: Instant) -> Option<AlertDto> {
        let digest: [u8; 32] = Sha256::digest(payload).into();
        if !self.initialized {
            self.initialized = true;
            self.last_hash = digest;
            return None;
        }
        if digest == self.last_hash {
            return None;
        }
        self.last_hash = digest;
        let cooldown = Duration::from_secs(rule.cooldown_seconds.max(15));
        if let Some(prev) = self.last_notified_at
            && now.duration_since(prev) < cooldown
        {
            return None;
        }
        self.last_notified_at = Some(now);
        Some(AlertDto {
            rule_id: rule.id.clone(),
            event_key: format!("gen:{}:{:02x}{:02x}", rule.id, digest[0], digest[1]),
            title: format!("{} — New activity", rule.name),
            body: "Contract state updated on Freenet. Tap to open.".to_owned(),
            open_url: rule.url.clone(),
            urgent: false,
        })
    }
}

enum RuleRuntime {
    Generic(GenericTracker),
    TerraFlux {
        cfg: TerraFluxRuleConfig,
        tracker: TerraFluxTracker,
    },
}

struct SharedState {
    status: WatcherStatusDto,
    pending_alerts: VecDeque<AlertDto>,
}

pub struct WatcherManager {
    rt: tokio::runtime::Runtime,
    shared: Arc<Mutex<SharedState>>,
    stop_tx: Mutex<Option<watch::Sender<bool>>>,
}

static WATCHER: OnceLock<Result<WatcherManager, String>> = OnceLock::new();

pub fn watcher_manager() -> Result<&'static WatcherManager, String> {
    WATCHER
        .get_or_init(|| {
            let rt = tokio::runtime::Builder::new_multi_thread()
                .worker_threads(1)
                .thread_name("freenet-dapp-watcher")
                .enable_all()
                .build()
                .map_err(|e| format!("failed to build watcher tokio runtime: {e}"))?;
            Ok(WatcherManager {
                rt,
                shared: Arc::new(Mutex::new(SharedState {
                    status: WatcherStatusDto::default(),
                    pending_alerts: VecDeque::new(),
                })),
                stop_tx: Mutex::new(None),
            })
        })
        .as_ref()
        .map_err(Clone::clone)
}

impl WatcherManager {
    pub fn start(&self, config_json: &str) -> Result<WatcherStatusDto, String> {
        let cfg: WatcherConfig = serde_json::from_str(config_json)
            .map_err(|e| format!("invalid watcher config: {e}"))?;
        if cfg.websocket_port == 0 {
            return Err("websocketPort must be > 0".to_owned());
        }
        let active_rules: Vec<(ContractInstanceId, WatchRule)> = cfg
            .rules
            .into_iter()
            .filter(|r| r.enabled)
            .filter_map(|r| {
                parse_contract_instance_id(&r.contract_id)
                    .ok()
                    .map(|cid| (cid, r))
            })
            .collect();

        self.stop_inner();

        if active_rules.is_empty() {
            let mut guard = self.shared.lock().unwrap_or_else(|e| e.into_inner());
            guard.status = WatcherStatusDto {
                running: false,
                connected: false,
                watched_count: 0,
                last_error: None,
            };
            return Ok(guard.status.clone());
        }

        let (tx, rx) = watch::channel(false);
        *self.stop_tx.lock().unwrap_or_else(|e| e.into_inner()) = Some(tx);

        let watched_count = active_rules.len();
        {
            let mut guard = self.shared.lock().unwrap_or_else(|e| e.into_inner());
            guard.status = WatcherStatusDto {
                running: true,
                connected: false,
                watched_count,
                last_error: None,
            };
        }

        let shared = Arc::clone(&self.shared);
        let port = cfg.websocket_port;
        self.rt.spawn(async move {
            run_watcher_loop(port, active_rules, shared, rx).await;
        });

        Ok(self.status())
    }

    pub fn stop(&self) -> WatcherStatusDto {
        self.stop_inner();
        let mut guard = self.shared.lock().unwrap_or_else(|e| e.into_inner());
        guard.status.running = false;
        guard.status.connected = false;
        guard.status.watched_count = 0;
        guard.status.clone()
    }

    pub fn poll_alerts(&self) -> Vec<AlertDto> {
        let mut guard = self.shared.lock().unwrap_or_else(|e| e.into_inner());
        guard.pending_alerts.drain(..).collect()
    }

    pub fn status(&self) -> WatcherStatusDto {
        self.shared
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .status
            .clone()
    }

    fn stop_inner(&self) {
        if let Some(tx) = self
            .stop_tx
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .take()
        {
            let _ = tx.send(true);
        }
    }
}

pub fn parse_contract_instance_id(b58: &str) -> Result<ContractInstanceId, String> {
    let raw = bs58::decode(b58.trim())
        .into_vec()
        .map_err(|e| format!("invalid base58 contract id: {e}"))?;
    let bytes: [u8; 32] = raw
        .try_into()
        .map_err(|_| "contract id must decode to 32 bytes".to_owned())?;
    Ok(ContractInstanceId::new(bytes))
}

fn push_alert(shared: &Arc<Mutex<SharedState>>, alert: AlertDto) {
    let mut guard = shared.lock().unwrap_or_else(|e| e.into_inner());
    while guard.pending_alerts.len() >= MAX_PENDING_ALERTS {
        guard.pending_alerts.pop_front();
    }
    guard.pending_alerts.push_back(alert);
}

async fn run_watcher_loop(
    port: u16,
    rules: Vec<(ContractInstanceId, WatchRule)>,
    shared: Arc<Mutex<SharedState>>,
    mut stop_rx: watch::Receiver<bool>,
) {
    let mut runtimes: HashMap<String, (WatchRule, RuleRuntime)> = HashMap::new();
    for (cid, rule) in &rules {
        let key_str = cid.to_string();
        let rt = if rule.mode.eq_ignore_ascii_case("terraflux") {
            RuleRuntime::TerraFlux {
                cfg: TerraFluxRuleConfig {
                    rule_id: rule.id.clone(),
                    site_name: rule.name.clone(),
                    open_url: rule.url.clone(),
                    nation_id: rule.nation_id,
                    nation_code: rule.nation_code.clone(),
                    notify_defense: rule.notify_defense,
                    notify_votes: rule.notify_votes,
                    notify_team: rule.notify_team,
                    notify_attack: rule.notify_attack,
                },
                tracker: TerraFluxTracker::default(),
            }
        } else {
            RuleRuntime::Generic(GenericTracker::default())
        };
        runtimes.insert(key_str, (rule.clone(), rt));
    }

    let mut backoff = RECONNECT_MIN_DELAY;
    let ws_url = format!("ws://127.0.0.1:{port}/v1/contract/command?encodingProtocol=native");

    while !*stop_rx.borrow() {
        match connect_async(&ws_url).await {
            Ok((stream, _)) => {
                backoff = RECONNECT_MIN_DELAY;
                {
                    let mut guard = shared.lock().unwrap_or_else(|e| e.into_inner());
                    guard.status.connected = true;
                    guard.status.last_error = None;
                }
                let mut client = WebApi::start(stream);

                // Subscribe (and fetch initial state) for every configured contract.
                let mut sub_ok = true;
                for (cid, _) in &rules {
                    let get_req = ClientRequest::ContractOp(ContractRequest::Get {
                        key: *cid,
                        return_contract_code: false,
                        subscribe: true,
                        blocking_subscribe: false,
                    });
                    if let Err(e) = client.send(get_req).await {
                        let mut guard = shared.lock().unwrap_or_else(|e| e.into_inner());
                        guard.status.last_error = Some(format!("subscribe send failed: {e}"));
                        sub_ok = false;
                        break;
                    }
                }

                if sub_ok {
                    loop {
                        tokio::select! {
                            changed = stop_rx.changed() => {
                                if changed.is_err() || *stop_rx.borrow() {
                                    let _ = client.send(ClientRequest::Disconnect { cause: None }).await;
                                    break;
                                }
                            }
                            msg = client.recv() => {
                                match msg {
                                    Ok(HostResponse::ContractResponse(resp)) => {
                                        handle_contract_response(resp, &mut runtimes, &shared);
                                    }
                                    Ok(_) => {}
                                    Err(e) => {
                                        let mut guard = shared.lock().unwrap_or_else(|e| e.into_inner());
                                        guard.status.connected = false;
                                        guard.status.last_error = Some(format!("ws recv error: {e}"));
                                        break;
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Err(e) => {
                let mut guard = shared.lock().unwrap_or_else(|e| e.into_inner());
                guard.status.connected = false;
                guard.status.last_error = Some(format!("ws connect failed: {e}"));
            }
        }

        if *stop_rx.borrow() {
            break;
        }
        tokio::select! {
            _ = tokio::time::sleep(backoff) => {}
            _ = stop_rx.changed() => {}
        }
        backoff = (backoff * 2).min(RECONNECT_MAX_DELAY);
    }

    let mut guard = shared.lock().unwrap_or_else(|e| e.into_inner());
    guard.status.running = false;
    guard.status.connected = false;
}

fn handle_contract_response(
    resp: ContractResponse,
    runtimes: &mut HashMap<String, (WatchRule, RuleRuntime)>,
    shared: &Arc<Mutex<SharedState>>,
) {
    let (key_str, bytes): (String, Vec<u8>) = match resp {
        ContractResponse::GetResponse { key, state, .. } => {
            (key.id().to_string(), state.as_ref().to_vec())
        }
        ContractResponse::UpdateNotification { key, update } => {
            let data = match update {
                freenet_stdlib::prelude::UpdateData::State(s) => s.into_bytes(),
                freenet_stdlib::prelude::UpdateData::Delta(d) => d.into_bytes(),
                freenet_stdlib::prelude::UpdateData::StateAndDelta { state, .. } => {
                    state.into_bytes()
                }
                _ => return,
            };
            (key.id().to_string(), data)
        }
        _ => return,
    };

    if bytes.is_empty() {
        return;
    }

    if let Some((rule, rt)) = runtimes.get_mut(&key_str) {
        match rt {
            RuleRuntime::Generic(tracker) => {
                if let Some(alert) = tracker.evaluate(&bytes, rule, Instant::now()) {
                    push_alert(shared, alert);
                }
            }
            RuleRuntime::TerraFlux { cfg, tracker } => {
                if let Ok(alerts) = tracker.evaluate_cbor(&bytes, cfg) {
                    for a in alerts {
                        push_alert(shared, a.into());
                    }
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn generic_watcher_dedups_and_respects_cooldown() {
        let rule = WatchRule {
            id: "r1".to_owned(),
            name: "River Chat".to_owned(),
            url: "http://127.0.0.1:7509/v1/contract/web/demo/".to_owned(),
            contract_id: "11111111111111111111111111111111".to_owned(),
            mode: "generic".to_owned(),
            enabled: true,
            cooldown_seconds: 60,
            nation_id: 0,
            nation_code: String::new(),
            notify_defense: true,
            notify_votes: true,
            notify_team: true,
            notify_attack: false,
        };
        let mut tracker = GenericTracker::default();
        let t0 = Instant::now();
        // Initial snapshot seeds silently
        assert!(tracker.evaluate(b"v1", &rule, t0).is_none());
        // Same bytes -> no alert
        assert!(
            tracker
                .evaluate(b"v1", &rule, t0 + Duration::from_secs(5))
                .is_none()
        );
        // New bytes -> fires alert!
        let a1 = tracker.evaluate(b"v2", &rule, t0 + Duration::from_secs(10));
        assert!(a1.is_some());
        // Another change inside cooldown window -> suppressed
        assert!(
            tracker
                .evaluate(b"v3", &rule, t0 + Duration::from_secs(30))
                .is_none()
        );
        // After cooldown expires -> fires again
        let a2 = tracker.evaluate(b"v4", &rule, t0 + Duration::from_secs(75));
        assert!(a2.is_some());
    }
}
