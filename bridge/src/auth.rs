use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::Arc;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;
use tokio::sync::{Mutex, oneshot};
use zeron_proto::{AgentLoginMode, AgentLoginPoll, AgentLoginStart, AgentLoginStatus, HarnessId};

struct FlowEntry {
    mode: AgentLoginMode,
    state: Arc<Mutex<AgentLoginPoll>>,
    code_tx: Option<oneshot::Sender<String>>,
    abort: Option<tokio::task::AbortHandle>,
}

#[derive(Clone, Default)]
pub struct AuthManager {
    flows: Arc<Mutex<HashMap<String, FlowEntry>>>,
}

impl AuthManager {
    pub async fn start(
        &self,
        harness_slug: &str,
        account_id: &str,
        profile_dir: &str,
    ) -> Result<AgentLoginStart, String> {
        let harness = HarnessId::from_slug(harness_slug)
            .ok_or_else(|| format!("Unknown harness: {harness_slug}"))?;
        let login_id = uuid::Uuid::new_v4().to_string();
        let profile = PathBuf::from(profile_dir);
        tokio::fs::create_dir_all(&profile)
            .await
            .map_err(|e| format!("Failed to prepare OAuth profile dir: {e}"))?;

        match harness {
            HarnessId::Codex => self.start_browser_loopback(login_id, account_id, profile).await,
            _ => self.start_paste_code(login_id, harness, account_id, profile).await,
        }
    }

    async fn start_browser_loopback(
        &self,
        login_id: String,
        account_id: &str,
        profile: PathBuf,
    ) -> Result<AgentLoginStart, String> {
        let listener = TcpListener::bind("127.0.0.1:0")
            .await
            .map_err(|e| format!("Failed to bind OAuth callback listener: {e}"))?;
        let port = listener
            .local_addr()
            .map_err(|e| format!("Missing callback port: {e}"))?
            .port();
        let state_token = uuid::Uuid::new_v4().simple().to_string();
        let redirect = format!("http%3A%2F%2F127.0.0.1%3A{port}%2Fauth%2Fcallback");
        let url = format!(
            "https://auth.openai.com/oauth/authorize?response_type=code&client_id=app_EMoamEEZ73f0CkXaXp7hrann&redirect_uri={redirect}&scope=openid%20profile%20email%20offline_access&state={state_token}"
        );

        let poll_state = Arc::new(Mutex::new(AgentLoginPoll {
            status: AgentLoginStatus::Pending,
            message: Some("Waiting for browser sign-in".to_string()),
            url: Some(url.clone()),
            callback_port: Some(port),
            code: None,
        }));

        let poll_clone = poll_state.clone();
        let acct = account_id.to_string();
        let handle = tokio::spawn(async move {
            let res = tokio::time::timeout(
                std::time::Duration::from_secs(600),
                accept_loopback_code(listener),
            )
            .await;
            let mut st = poll_clone.lock().await;
            match res {
                Ok(Ok(code)) => {
                    let marker = serde_json::json!({
                        "accountId": acct,
                        "code": code,
                    });
                    if let Err(e) = tokio::fs::write(profile.join("oauth_callback.json"), marker.to_string()).await {
                        st.status = AgentLoginStatus::Error;
                        st.message = Some(format!("Failed to persist OAuth state: {e}"));
                    } else {
                        st.status = AgentLoginStatus::Done;
                        st.message = Some("Signed in".to_string());
                    }
                }
                Ok(Err(err)) => {
                    st.status = AgentLoginStatus::Error;
                    st.message = Some(err);
                }
                Err(_) => {
                    st.status = AgentLoginStatus::Error;
                    st.message = Some("Sign-in timed out".to_string());
                }
            }
        });

        self.flows.lock().await.insert(
            login_id.clone(),
            FlowEntry {
                mode: AgentLoginMode::Browser,
                state: poll_state,
                code_tx: None,
                abort: Some(handle.abort_handle()),
            },
        );

        Ok(AgentLoginStart {
            login_id,
            url,
            mode: AgentLoginMode::Browser,
            callback_port: Some(port),
        })
    }

    async fn start_paste_code(
        &self,
        login_id: String,
        harness: HarnessId,
        account_id: &str,
        profile: PathBuf,
    ) -> Result<AgentLoginStart, String> {
        let url = match harness {
            HarnessId::ClaudeCode => "https://claude.ai/oauth/authorize?response_type=code".to_string(),
            other => format!("https://agentcore.local/oauth/{}", other.as_str()),
        };
        let poll_state = Arc::new(Mutex::new(AgentLoginPoll {
            status: AgentLoginStatus::Pending,
            message: Some("Paste the authorization code to complete sign-in".to_string()),
            url: Some(url.clone()),
            callback_port: None,
            code: None,
        }));
        let (code_tx, code_rx) = oneshot::channel::<String>();
        let poll_clone = poll_state.clone();
        let acct = account_id.to_string();
        let handle = tokio::spawn(async move {
            if let Ok(code) = code_rx.await {
                let trimmed = code.trim();
                let mut st = poll_clone.lock().await;
                if trimmed.is_empty() {
                    st.status = AgentLoginStatus::Error;
                    st.message = Some("Authorization code cannot be empty".to_string());
                } else {
                    let marker = serde_json::json!({
                        "accountId": acct,
                        "code": trimmed,
                    });
                    if let Err(e) = tokio::fs::write(profile.join("oauth_code.json"), marker.to_string()).await {
                        st.status = AgentLoginStatus::Error;
                        st.message = Some(format!("Failed to persist OAuth code: {e}"));
                    } else {
                        st.status = AgentLoginStatus::Done;
                        st.message = Some("Signed in".to_string());
                    }
                }
            }
        });

        self.flows.lock().await.insert(
            login_id.clone(),
            FlowEntry {
                mode: AgentLoginMode::PasteCode,
                state: poll_state,
                code_tx: Some(code_tx),
                abort: Some(handle.abort_handle()),
            },
        );

        Ok(AgentLoginStart {
            login_id,
            url,
            mode: AgentLoginMode::PasteCode,
            callback_port: None,
        })
    }

    pub async fn poll(&self, login_id: &str) -> Result<AgentLoginPoll, String> {
        let state = {
            let flows = self.flows.lock().await;
            flows
                .get(login_id)
                .map(|f| f.state.clone())
                .ok_or_else(|| format!("Unknown loginId: {login_id}"))?
        };
        let poll = state.lock().await.clone();
        Ok(poll)
    }

    pub async fn submit_code(&self, login_id: &str, code: String) -> Result<AgentLoginPoll, String> {
        let (tx, state) = {
            let mut flows = self.flows.lock().await;
            let entry = flows
                .get_mut(login_id)
                .ok_or_else(|| format!("Unknown loginId: {login_id}"))?;
            if entry.mode != AgentLoginMode::PasteCode {
                return Err("Login flow does not accept pasted codes".to_string());
            }
            let tx = entry
                .code_tx
                .take()
                .ok_or_else(|| "Authorization code already submitted".to_string())?;
            (tx, entry.state.clone())
        };
        let _ = tx.send(code);
        tokio::task::yield_now().await;
        let poll = state.lock().await.clone();
        Ok(poll)
    }

    pub async fn cancel(&self, login_id: &str) -> Result<(), String> {
        if let Some(mut entry) = self.flows.lock().await.remove(login_id) {
            if let Some(abort) = entry.abort.take() {
                abort.abort();
            }
        }
        Ok(())
    }
}

async fn accept_loopback_code(listener: TcpListener) -> Result<String, String> {
    let (mut stream, _) = listener
        .accept()
        .await
        .map_err(|e| format!("Callback accept failed: {e}"))?;
    let mut buf = [0u8; 4096];
    let n = stream
        .read(&mut buf)
        .await
        .map_err(|e| format!("Callback read failed: {e}"))?;
    let req = String::from_utf8_lossy(&buf[..n]);
    let first_line = req.lines().next().unwrap_or("");
    let query = first_line
        .split_whitespace()
        .nth(1)
        .and_then(|path| path.split_once('?').map(|(_, q)| q))
        .unwrap_or("");
    let code = query
        .split('&')
        .filter_map(|pair| pair.split_once('='))
        .find(|(k, _)| *k == "code")
        .map(|(_, v)| v.to_string());

    let body = if code.is_some() {
        "<html><body><h3>Signed in. You may return to AgentCore.</h3></body></html>"
    } else {
        "<html><body><h3>Sign-in failed: missing code.</h3></body></html>"
    };
    let resp = format!(
        "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
        body.len(),
        body
    );
    let _ = stream.write_all(resp.as_bytes()).await;
    code.ok_or_else(|| "Missing OAuth code in callback".to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn paste_code_login_completes_and_persists_marker() {
        let tmp = std::env::temp_dir().join(format!("agentcore-auth-test-{}", uuid::Uuid::new_v4()));
        let mgr = AuthManager::default();
        let start = mgr
            .start("claude-code", "acc-1", tmp.to_str().unwrap())
            .await
            .unwrap();
        assert_eq!(start.mode, AgentLoginMode::PasteCode);

        let pending = mgr.poll(&start.login_id).await.unwrap();
        assert_eq!(pending.status, AgentLoginStatus::Pending);

        let done = mgr
            .submit_code(&start.login_id, "auth-code-123".to_string())
            .await
            .unwrap();
        assert_eq!(done.status, AgentLoginStatus::Done);
        assert!(tmp.join("oauth_code.json").exists());

        mgr.cancel(&start.login_id).await.unwrap();
        let _ = std::fs::remove_dir_all(&tmp);
    }
}
