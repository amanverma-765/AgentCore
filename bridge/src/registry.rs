use std::sync::Arc;
use zeron_harness::{
    ClaudeHarness, CodexHarness, CursorHarness, Harness, MuseHarness, OmpHarness, OpencodeHarness,
    PiHarness,
};
use zeron_proto::HarnessId;

pub fn build_harnesses() -> Vec<Arc<dyn Harness>> {
    vec![
        Arc::new(ClaudeHarness::default()),
        Arc::new(CodexHarness::default()),
        Arc::new(CursorHarness::default()),
        Arc::new(OpencodeHarness::default()),
        Arc::new(PiHarness::default()),
        Arc::new(MuseHarness::default()),
        Arc::new(OmpHarness::default()),
    ]
}

pub fn find_harness<'a>(
    harnesses: &'a [Arc<dyn Harness>],
    slug: &str,
) -> Option<&'a Arc<dyn Harness>> {
    let target = HarnessId::from_slug(slug)?;
    harnesses.iter().find(|h| h.id() == target)
}
