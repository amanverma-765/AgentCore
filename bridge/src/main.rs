mod auth;
mod git;
mod protocol;
mod server;

use std::net::SocketAddr;

#[tokio::main]
async fn main() {
    tracing_subscriber::fmt::init();

    let port: u16 = std::env::var("AGENTCORE_BRIDGE_PORT")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(43210);
    let token = std::env::var("AGENTCORE_BRIDGE_TOKEN").ok();
    let addr: SocketAddr = ([127, 0, 0, 1], port).into();

    if let Err(e) = server::run_server(addr, token).await {
        tracing::error!("agentcore-bridge exited with error: {e}");
        std::process::exit(1);
    }
}
