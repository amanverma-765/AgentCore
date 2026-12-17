use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(Debug, Deserialize)]
pub struct JsonRpcRequest {
    pub jsonrpc: String,
    #[serde(default)]
    pub id: Option<Value>,
    pub method: String,
    #[serde(default)]
    pub params: Value,
}

#[derive(Debug, Serialize)]
pub struct JsonRpcResponse {
    pub jsonrpc: &'static str,
    pub id: Value,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub result: Option<Value>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<JsonRpcError>,
}

impl JsonRpcResponse {
    pub fn ok(id: Value, result: Value) -> Self {
        Self {
            jsonrpc: "2.0",
            id,
            result: Some(result),
            error: None,
        }
    }

    pub fn err(id: Value, code: i64, message: impl Into<String>) -> Self {
        Self {
            jsonrpc: "2.0",
            id,
            result: None,
            error: Some(JsonRpcError {
                code,
                message: message.into(),
            }),
        }
    }
}

#[derive(Debug, Serialize)]
pub struct JsonRpcError {
    pub code: i64,
    pub message: String,
}

#[derive(Debug, Serialize)]
pub struct JsonRpcNotification<T: Serialize> {
    pub jsonrpc: &'static str,
    pub method: &'static str,
    pub params: T,
}

impl<T: Serialize> JsonRpcNotification<T> {
    pub fn new(method: &'static str, params: T) -> Self {
        Self {
            jsonrpc: "2.0",
            method,
            params,
        }
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HarnessModelsParams {
    pub harness_id: String,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HarnessCommandsParams {
    pub harness_id: String,
    pub cwd: String,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HarnessInstallParams {
    pub harness_id: String,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GitRepoParams {
    pub repo_path: String,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GitDiffParams {
    pub repo_path: String,
    pub path: Option<String>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GitHistoryParams {
    pub repo_path: String,
    #[serde(default = "default_history_limit")]
    pub limit: usize,
    pub cursor: Option<usize>,
}

fn default_history_limit() -> usize {
    50
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GitWorktreeDeleteParams {
    pub repo_path: String,
    pub worktree_path: String,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AuthStartParams {
    pub harness_id: String,
    pub account_id: String,
    pub profile_dir: String,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AuthLoginIdParams {
    pub login_id: String,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AuthSubmitCodeParams {
    pub login_id: String,
    pub code: String,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionRunParams {
    pub thread_id: String,
    #[serde(flatten)]
    pub run_request: zeron_proto::RunRequest,
    #[serde(default)]
    pub mcp: Option<zeron_proto::McpServer>,
    #[serde(default)]
    pub extra_mcp: Vec<zeron_proto::McpServer>,
    #[serde(default)]
    pub env: std::collections::BTreeMap<String, String>,
    #[serde(default)]
    pub system_instructions: Option<String>,
    #[serde(default)]
    pub disable_native_subagents: bool,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionSteerParams {
    pub thread_id: String,
    pub message: String,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionInterruptParams {
    pub thread_id: String,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionRespondInputParams {
    pub thread_id: String,
    pub request_id: String,
    pub answers: Vec<zeron_proto::UserInputAnswer>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionEventParams {
    pub thread_id: String,
    pub seq: u64,
    pub event: zeron_proto::AgentEvent,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub provider_meta: Option<Value>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionInputRequestedParams {
    pub thread_id: String,
    pub request_id: String,
    pub questions: Vec<zeron_proto::UserInputQuestion>,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_session_run_request() {
        let raw = r#"{
            "jsonrpc": "2.0",
            "id": 1,
            "method": "session.run",
            "params": {
                "threadId": "th-1",
                "harness": "claude-code",
                "model": "claude-sonnet-4-5",
                "prompt": "Hello",
                "cwd": "/root/ws",
                "sandbox": "danger-full-access",
                "plan": true,
                "reasoning": "high",
                "access": "auto-accept-edits",
                "autoApprove": true,
                "attachments": ["/var/lib/a.png"],
                "env": {"ANTHROPIC_API_KEY": "sk-test"}
            }
        }"#;
        let req: JsonRpcRequest = serde_json::from_str(raw).unwrap();
        assert_eq!(req.method, "session.run");
        let params: SessionRunParams = serde_json::from_value(req.params).unwrap();
        assert_eq!(params.thread_id, "th-1");
        assert_eq!(params.run_request.harness, Some(zeron_proto::HarnessId::ClaudeCode));
        assert_eq!(params.run_request.cwd, "/root/ws");
        assert!(params.run_request.plan);
        assert_eq!(params.run_request.attachments, vec!["/var/lib/a.png"]);
        assert_eq!(params.env.get("ANTHROPIC_API_KEY").unwrap(), "sk-test");
    }

    #[test]
    fn serializes_ok_and_error_responses() {
        let ok = serde_json::to_string(&JsonRpcResponse::ok(
            serde_json::json!(42),
            serde_json::json!({"status": "ok"}),
        ))
        .unwrap();
        assert!(ok.contains("\"result\":{\"status\":\"ok\"}"));
        assert!(!ok.contains("\"error\""));

        let err = serde_json::to_string(&JsonRpcResponse::err(
            serde_json::json!(42),
            -32601,
            "Method not found",
        ))
        .unwrap();
        assert!(err.contains("\"code\":-32601"));
        assert!(!err.contains("\"result\""));
    }
}
