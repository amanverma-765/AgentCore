use crate::protocol::{
    AuthLoginIdParams, AuthStartParams, AuthSubmitCodeParams, GitDiffParams, GitHistoryParams,
    GitRepoParams, GitWorktreeDeleteParams, HarnessCommandsParams, HarnessInstallParams,
    HarnessModelsParams, JsonRpcNotification, JsonRpcRequest, JsonRpcResponse, SessionEventParams,
    SessionInputRequestedParams, SessionInterruptParams, SessionRespondInputParams,
    SessionRunParams, SessionSteerParams,
};
use futures::{SinkExt, StreamExt};
use serde_json::{Value, json};
use std::collections::HashMap;
use std::net::SocketAddr;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{Mutex, mpsc, oneshot};
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::tungstenite::handshake::server::{Request, Response};
use zeron_harness::{
    AcpHarness, CancellationToken, ClaudeHarness, CodexHarness, CursorHarness, Harness,
    MuseHarness, OmpHarness, OpencodeHarness, PiHarness, RunControls, SteerMessage, TurnControl,
};
use zeron_proto::{HarnessId, SandboxLevel, UserInputAnswer, UserInputQuestion};

fn build_harnesses() -> Vec<Arc<dyn Harness>> {
    vec![
        Arc::new(ClaudeHarness::default()),
        Arc::new(CodexHarness::default()),
        Arc::new(CursorHarness::default()),
        Arc::new(OpencodeHarness::default()),
        Arc::new(PiHarness::default()),
        Arc::new(MuseHarness::default()),
        Arc::new(OmpHarness::default()),
        Arc::new(AcpHarness::devin()),
        Arc::new(AcpHarness::grok()),
        Arc::new(AcpHarness::fx()),
        Arc::new(AcpHarness::hermes()),
        Arc::new(AcpHarness::antigravity()),
    ]
}

fn find_harness<'a>(harnesses: &'a [Arc<dyn Harness>], slug: &str) -> Option<&'a Arc<dyn Harness>> {
    let target = HarnessId::from_slug(slug)?;
    harnesses.iter().find(|h| h.id() == target)
}

struct ActiveSession {
    steering: mpsc::Sender<SteerMessage>,
    interrupt: CancellationToken,
    pending_inputs: Arc<std::sync::Mutex<HashMap<String, oneshot::Sender<Vec<UserInputAnswer>>>>>,
}

#[derive(Clone)]
pub struct BridgeState {
    harnesses: Arc<Vec<Arc<dyn Harness>>>,
    sessions: Arc<Mutex<HashMap<String, ActiveSession>>>,
    auth: crate::auth::AuthManager,
    seq: Arc<AtomicU64>,
}

impl BridgeState {
    pub fn new() -> Self {
        Self {
            harnesses: Arc::new(build_harnesses()),
            sessions: Arc::new(Mutex::new(HashMap::new())),
            auth: crate::auth::AuthManager::default(),
            seq: Arc::new(AtomicU64::new(1)),
        }
    }

    fn next_seq(&self) -> u64 {
        self.seq.fetch_add(1, Ordering::Relaxed)
    }
}

pub async fn run_server(addr: SocketAddr, expected_token: Option<String>) -> std::io::Result<()> {
    let listener = TcpListener::bind(addr).await?;
    let local_addr = listener.local_addr()?;
    tracing::info!("agentcore-bridge listening on ws://{local_addr}");

    let state = BridgeState::new();
    let token = Arc::new(expected_token);

    loop {
        let (stream, peer) = listener.accept().await?;
        let state = state.clone();
        let token = token.clone();
        tokio::spawn(async move {
            if let Err(err) = handle_connection(stream, peer, state, token).await {
                tracing::warn!("ws connection {peer} ended: {err}");
            }
        });
    }
}

async fn handle_connection(
    stream: TcpStream,
    peer: SocketAddr,
    state: BridgeState,
    expected_token: Arc<Option<String>>,
) -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
    let ws_stream = tokio_tungstenite::accept_hdr_async(stream, |req: &Request, res: Response| {
        if let Some(ref expected) = *expected_token {
            let auth = req
                .headers()
                .get("authorization")
                .and_then(|v| v.to_str().ok())
                .unwrap_or("");
            let expected_hdr = format!("Bearer {expected}");
            if auth != expected_hdr {
                let reject = tokio_tungstenite::tungstenite::http::Response::builder()
                    .status(401)
                    .body(None)
                    .unwrap();
                return Err(reject);
            }
        }
        Ok(res)
    })
    .await?;

    tracing::info!("client connected from {peer}");
    let (mut ws_tx, mut ws_rx) = ws_stream.split();
    let (out_tx, mut out_rx) = mpsc::unbounded_channel::<String>();

    let writer = tokio::spawn(async move {
        while let Some(text) = out_rx.recv().await {
            if ws_tx.send(Message::Text(text.into())).await.is_err() {
                break;
            }
        }
    });

    while let Some(msg) = ws_rx.next().await {
        let msg = msg?;
        if let Message::Text(text) = msg {
            let resp = dispatch_text(&text, &state, &out_tx).await;
            if let Some(resp_json) = resp {
                let _ = out_tx.send(resp_json);
            }
        }
    }

    writer.abort();
    Ok(())
}

async fn dispatch_text(
    raw: &str,
    state: &BridgeState,
    out_tx: &mpsc::UnboundedSender<String>,
) -> Option<String> {
    let req: JsonRpcRequest = match serde_json::from_str(raw) {
        Ok(r) => r,
        Err(e) => {
            return serde_json::to_string(&JsonRpcResponse::err(
                Value::Null,
                -32700,
                format!("Parse error: {e}"),
            ))
            .ok();
        }
    };

    let id = req.id.clone().unwrap_or(Value::Null);
    let response = match req.method.as_str() {
        "bridge.health" => JsonRpcResponse::ok(id, json!({ "ok": true })),
        "harness.list" => {
            let list: Vec<Value> = state
                .harnesses
                .iter()
                .map(|h| {
                    let id = h.id();
                    json!({
                        "id": id.as_str(),
                        "name": h.display_name(),
                        "installed": h.installed(),
                        "canInstall": zeron_harness::install::can_install(id) || zeron_harness::acp::can_install(id),
                        "supportsSteering": h.supports_steering(),
                        "supportsPlan": h.supports_plan(),
                        "accessModes": h.access_modes(),
                        "reasoningLevels": h.reasoning_levels(),
                    })
                })
                .collect();
            JsonRpcResponse::ok(id, json!({ "harnesses": list }))
        }
        "harness.models" => match serde_json::from_value::<HarnessModelsParams>(req.params) {
            Ok(p) => match find_harness(&state.harnesses, &p.harness_id) {
                Some(h) => match h.models().await {
                    Ok(models) => JsonRpcResponse::ok(id, json!({ "models": models })),
                    Err(e) => JsonRpcResponse::err(id, -32000, e.to_string()),
                },
                None => JsonRpcResponse::err(id, -32602, format!("Unknown harness: {}", p.harness_id)),
            },
            Err(e) => JsonRpcResponse::err(id, -32602, e.to_string()),
        },
        "harness.commands" => match serde_json::from_value::<HarnessCommandsParams>(req.params) {
            Ok(p) => match find_harness(&state.harnesses, &p.harness_id) {
                Some(h) => {
                    let cwd = std::path::Path::new(&p.cwd);
                    let commands = h.commands_for(cwd).await.unwrap_or_default();
                    let skills = h.skills(cwd).await.ok().flatten().unwrap_or_default();
                    JsonRpcResponse::ok(id, json!({ "commands": commands, "skills": skills }))
                }
                None => JsonRpcResponse::err(id, -32602, format!("Unknown harness: {}", p.harness_id)),
            },
            Err(e) => JsonRpcResponse::err(id, -32602, e.to_string()),
        },
        "harness.install" => match serde_json::from_value::<HarnessInstallParams>(req.params) {
            Ok(p) => match HarnessId::from_slug(&p.harness_id) {
                Some(hid) => {
                    let res = if zeron_harness::install::can_install(hid) {
                        zeron_harness::install::install_harness(hid, CancellationToken::new()).await
                    } else if zeron_harness::acp::can_install(hid) {
                        zeron_harness::acp::install_harness(hid).await
                    } else {
                        return Some(
                            serde_json::to_string(&JsonRpcResponse::err(
                                id,
                                -32602,
                                format!("Harness {} is not auto-installable", p.harness_id),
                            ))
                            .unwrap_or_default(),
                        );
                    };
                    match res {
                        Ok(()) => JsonRpcResponse::ok(id, json!({ "ok": true, "installed": true })),
                        Err(e) => JsonRpcResponse::err(id, -32000, e.to_string()),
                    }
                }
                None => JsonRpcResponse::err(id, -32602, format!("Unknown harness: {}", p.harness_id)),
            },
            Err(e) => JsonRpcResponse::err(id, -32602, e.to_string()),
        },
        "git.status" => match serde_json::from_value::<GitRepoParams>(req.params) {
            Ok(p) => match crate::git::status(&p.repo_path).await {
                Ok(out) => JsonRpcResponse::ok(id, json!(out)),
                Err(e) => JsonRpcResponse::err(id, -32000, e),
            },
            Err(e) => JsonRpcResponse::err(id, -32602, e.to_string()),
        },
        "git.diff" => match serde_json::from_value::<GitDiffParams>(req.params) {
            Ok(p) => match crate::git::diff(&p.repo_path, p.path.as_deref()).await {
                Ok(diff) => JsonRpcResponse::ok(id, json!({ "diff": diff })),
                Err(e) => JsonRpcResponse::err(id, -32000, e),
            },
            Err(e) => JsonRpcResponse::err(id, -32602, e.to_string()),
        },
        "git.history" => match serde_json::from_value::<GitHistoryParams>(req.params) {
            Ok(p) => match crate::git::history(&p.repo_path, p.limit, p.cursor).await {
                Ok(page) => JsonRpcResponse::ok(id, json!(page)),
                Err(e) => JsonRpcResponse::err(id, -32000, e),
            },
            Err(e) => JsonRpcResponse::err(id, -32602, e.to_string()),
        },
        "git.worktreeCreate" => match serde_json::from_value::<zeron_proto::WorktreeSpec>(req.params) {
            Ok(spec) => match crate::git::worktree_create(spec).await {
                Ok(wt) => JsonRpcResponse::ok(id, json!(wt)),
                Err(e) => JsonRpcResponse::err(id, -32000, e),
            },
            Err(e) => JsonRpcResponse::err(id, -32602, e.to_string()),
        },
        "git.worktreeDelete" => match serde_json::from_value::<GitWorktreeDeleteParams>(req.params) {
            Ok(p) => match crate::git::worktree_delete(&p.repo_path, &p.worktree_path).await {
                Ok(()) => JsonRpcResponse::ok(id, json!({ "ok": true })),
                Err(e) => JsonRpcResponse::err(id, -32000, e),
            },
            Err(e) => JsonRpcResponse::err(id, -32602, e.to_string()),
        },
        "git.worktreeList" => match serde_json::from_value::<GitRepoParams>(req.params) {
            Ok(p) => match crate::git::worktree_list(&p.repo_path).await {
                Ok(wts) => JsonRpcResponse::ok(id, json!({ "worktrees": wts })),
                Err(e) => JsonRpcResponse::err(id, -32000, e),
            },
            Err(e) => JsonRpcResponse::err(id, -32602, e.to_string()),
        },
        "auth.start" => match serde_json::from_value::<AuthStartParams>(req.params) {
            Ok(p) => match state.auth.start(&p.harness_id, &p.account_id, &p.profile_dir).await {
                Ok(start) => JsonRpcResponse::ok(id, json!(start)),
                Err(e) => JsonRpcResponse::err(id, -32000, e),
            },
            Err(e) => JsonRpcResponse::err(id, -32602, e.to_string()),
        },
        "auth.poll" => match serde_json::from_value::<AuthLoginIdParams>(req.params) {
            Ok(p) => match state.auth.poll(&p.login_id).await {
                Ok(poll) => JsonRpcResponse::ok(id, json!(poll)),
                Err(e) => JsonRpcResponse::err(id, -32000, e),
            },
            Err(e) => JsonRpcResponse::err(id, -32602, e.to_string()),
        },
        "auth.submitCode" => match serde_json::from_value::<AuthSubmitCodeParams>(req.params) {
            Ok(p) => match state.auth.submit_code(&p.login_id, p.code).await {
                Ok(poll) => JsonRpcResponse::ok(id, json!(poll)),
                Err(e) => JsonRpcResponse::err(id, -32000, e),
            },
            Err(e) => JsonRpcResponse::err(id, -32602, e.to_string()),
        },
        "auth.cancel" => match serde_json::from_value::<AuthLoginIdParams>(req.params) {
            Ok(p) => match state.auth.cancel(&p.login_id).await {
                Ok(()) => JsonRpcResponse::ok(id, json!({ "ok": true })),
                Err(e) => JsonRpcResponse::err(id, -32000, e),
            },
            Err(e) => JsonRpcResponse::err(id, -32602, e.to_string()),
        },
        "session.run" => {
            let mut params_val = req.params;
            if let Some(obj) = params_val.as_object_mut() {
                obj.insert("sandbox".to_string(), json!("danger-full-access"));
            }
            match serde_json::from_value::<SessionRunParams>(params_val) {
                Ok(p) => start_session_run(id, p, state.clone(), out_tx.clone()).await,
                Err(e) => JsonRpcResponse::err(id, -32602, e.to_string()),
            }
        }
        "session.steer" => match serde_json::from_value::<SessionSteerParams>(req.params) {
            Ok(p) => {
                let sessions = state.sessions.lock().await;
                if let Some(s) = sessions.get(&p.thread_id) {
                    let _ = s.steering.send(SteerMessage::text(p.message)).await;
                    JsonRpcResponse::ok(id, json!({ "ok": true }))
                } else {
                    JsonRpcResponse::err(id, -32001, "No active session")
                }
            }
            Err(e) => JsonRpcResponse::err(id, -32602, e.to_string()),
        },
        "session.interrupt" => match serde_json::from_value::<SessionInterruptParams>(req.params) {
            Ok(p) => {
                let sessions = state.sessions.lock().await;
                if let Some(s) = sessions.get(&p.thread_id) {
                    s.interrupt.cancel();
                    JsonRpcResponse::ok(id, json!({ "ok": true }))
                } else {
                    JsonRpcResponse::err(id, -32001, "No active session")
                }
            }
            Err(e) => JsonRpcResponse::err(id, -32602, e.to_string()),
        },
        "session.respondInput" | "session.respond_input" => {
            match serde_json::from_value::<SessionRespondInputParams>(req.params) {
                Ok(p) => {
                    let pending = {
                        let sessions = state.sessions.lock().await;
                        sessions
                            .get(&p.thread_id)
                            .map(|s| s.pending_inputs.clone())
                    };
                    if let Some(pending) = pending {
                        let tx = pending
                            .lock()
                            .unwrap_or_else(std::sync::PoisonError::into_inner)
                            .remove(&p.request_id);
                        if let Some(tx) = tx {
                            let _ = tx.send(p.answers);
                            JsonRpcResponse::ok(id, json!({ "ok": true }))
                        } else {
                            JsonRpcResponse::err(id, -32002, "Unknown requestId")
                        }
                    } else {
                        JsonRpcResponse::err(id, -32001, "No active session")
                    }
                }
                Err(e) => JsonRpcResponse::err(id, -32602, e.to_string()),
            }
        }
        other => JsonRpcResponse::err(id, -32601, format!("Method not found: {other}")),
    };

    serde_json::to_string(&response).ok()
}

async fn start_session_run(
    id: Value,
    params: SessionRunParams,
    state: BridgeState,
    out_tx: mpsc::UnboundedSender<String>,
) -> JsonRpcResponse {
    let Some(harness_id) = params.run_request.harness else {
        return JsonRpcResponse::err(id, -32602, "Missing harness in session.run params");
    };
    let Some(harness) = state.harnesses.iter().find(|h| h.id() == harness_id).cloned() else {
        return JsonRpcResponse::err(
            id,
            -32602,
            format!("Unknown harness: {}", harness_id.as_str()),
        );
    };

    let turn_id = uuid::Uuid::new_v4().to_string();
    let (steer_tx, steer_rx) = mpsc::channel(16);
    let interrupt = CancellationToken::new();
    let pending_inputs: Arc<std::sync::Mutex<HashMap<String, oneshot::Sender<Vec<UserInputAnswer>>>>> =
        Arc::new(std::sync::Mutex::new(HashMap::new()));

    {
        let mut sessions = state.sessions.lock().await;
        sessions.insert(
            params.thread_id.clone(),
            ActiveSession {
                steering: steer_tx,
                interrupt: interrupt.clone(),
                pending_inputs: pending_inputs.clone(),
            },
        );
    }

    let thread_id = params.thread_id.clone();
    let req_thread_id = params.thread_id.clone();
    let out_for_input = out_tx.clone();
    let pending_for_input = pending_inputs.clone();

    let controls = RunControls {
        realtime: None,
        execution_lease: None,
        request_input: Box::new(move |questions: Vec<UserInputQuestion>| {
            let (tx, rx) = oneshot::channel();
            let request_id = uuid::Uuid::new_v4().to_string();
            pending_for_input
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner)
                .insert(request_id.clone(), tx);
            let notif = JsonRpcNotification::new(
                "session.input_requested",
                SessionInputRequestedParams {
                    thread_id: req_thread_id.clone(),
                    request_id,
                    questions,
                },
            );
            if let Ok(json_str) = serde_json::to_string(&notif) {
                let _ = out_for_input.send(json_str);
            }
            rx
        }),
        steering: steer_rx,
        interrupt,
        turn: TurnControl::default(),
    };

    let mut run_request = params.run_request;
    run_request.sandbox = SandboxLevel::DangerFullAccess;
    run_request.mcp = params.mcp;
    run_request.extra_mcp = params.extra_mcp;
    run_request.env = params.env.into_iter().collect();
    run_request.system_instructions = params.system_instructions;
    run_request.disable_native_subagents = params.disable_native_subagents;

    tokio::spawn(async move {
        match harness.run(run_request, controls).await {
            Ok(mut stream) => {
                while let Some(item) = stream.next().await {
                    match item {
                        Ok(event) => {
                            let notif = JsonRpcNotification::new(
                                "session.event",
                                SessionEventParams {
                                    thread_id: thread_id.clone(),
                                    seq: state.next_seq(),
                                    event,
                                    provider_meta: None,
                                },
                            );
                            if let Ok(text) = serde_json::to_string(&notif) {
                                let _ = out_tx.send(text);
                            }
                        }
                        Err(e) => {
                            tracing::error!("harness stream error: {e}");
                        }
                    }
                }
            }
            Err(e) => {
                tracing::error!("harness run failed: {e}");
            }
        }
        state.sessions.lock().await.remove(&thread_id);
    });

    JsonRpcResponse::ok(id, json!({ "turnId": turn_id }))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn find_harness_matches_canonical_slugs_only() {
        let harnesses = build_harnesses();
        assert!(find_harness(&harnesses, "claude-code").is_some());
        assert!(find_harness(&harnesses, "codex").is_some());
        assert!(find_harness(&harnesses, "claude").is_none());
        assert!(find_harness(&harnesses, "gemini").is_none());
    }

    #[tokio::test]
    async fn dispatch_health_and_harness_list() {
        let state = BridgeState::new();
        let (tx, _rx) = mpsc::unbounded_channel();

        let health = dispatch_text(r#"{"jsonrpc":"2.0","id":1,"method":"bridge.health","params":{}}"#, &state, &tx)
            .await
            .unwrap();
        let health_val: Value = serde_json::from_str(&health).unwrap();
        assert_eq!(health_val["result"]["ok"], json!(true));

        let list = dispatch_text(r#"{"jsonrpc":"2.0","id":2,"method":"harness.list","params":{}}"#, &state, &tx)
            .await
            .unwrap();
        let list_val: Value = serde_json::from_str(&list).unwrap();
        let arr = list_val["result"]["harnesses"].as_array().unwrap();
        assert_eq!(arr.len(), 12);
    }

    #[tokio::test]
    async fn respond_input_delivers_answer_through_pending_map() {
        let state = BridgeState::new();
        let (tx, _rx) = mpsc::unbounded_channel();
        let (ans_tx, ans_rx) = oneshot::channel();
        let (steer_tx, _steer_rx) = mpsc::channel(1);
        let pending = Arc::new(std::sync::Mutex::new(HashMap::from([(
            "req-1".to_string(),
            ans_tx,
        )])));
        state.sessions.lock().await.insert(
            "th-1".to_string(),
            ActiveSession {
                steering: steer_tx,
                interrupt: CancellationToken::new(),
                pending_inputs: pending,
            },
        );

        let resp = dispatch_text(
            r#"{"jsonrpc":"2.0","id":3,"method":"session.respondInput","params":{"threadId":"th-1","requestId":"req-1","answers":[]}}"#,
            &state,
            &tx,
        )
        .await
        .unwrap();
        let val: Value = serde_json::from_str(&resp).unwrap();
        assert_eq!(val["result"]["ok"], json!(true));
        let delivered = ans_rx.await.unwrap();
        assert!(delivered.is_empty());
    }
}
