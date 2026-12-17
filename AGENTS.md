## Agent skills

### Issue tracker

Issues are tracked in GitHub Issues (`amanverma-765/AgentCore`) via the `gh` CLI. See `docs/agents/issue-tracker.md`.

### Triage labels

Uses the default five canonical triage labels (`needs-triage`, `needs-info`, `ready-for-agent`, `ready-for-human`, `wontfix`). See `docs/agents/triage-labels.md`.

### Domain docs

Single-context layout (`GLOSSARY.md` and `docs/adr/` at the repo root). See `docs/agents/domain.md`.

## Architecture & Code Standards

- **Zero backward-compatibility compromises:** Never choose a suboptimal API, schema, or architecture for backward compatibility. Do not add legacy shims, dual APIs, fallback wrappers, or migration workarounds—always choose the cleanest, best-in-class design and replace old shapes directly.
