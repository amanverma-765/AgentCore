# Glossary

## Transcript Content
Typed content of a single entry in a thread's transcript (a user message, assistant response, reasoning trace, tool call, usage summary, generated image, or visual artifact).

## Tool Call
A single invocation of an agent tool within a turn, tracking its lifecycle from start through completion (`RUNNING`, `COMPLETED`, or `FAILED`) along with any output, file diff, preview paths, or exit code.

## Plan Usage
Subscription quota and rate-limit usage windows reported by a harness (`windows` and optional `planLabel`), distinct from **Plan Mode** (an execution mode where the agent plans before editing).

## User Input Question
A structured prompt emitted by a running agent asking the user to choose from options, enter text, or approve an action (single `["Yes", "No"]` question with an `"Approve..."` header).

## User Input Answer
The user's structured response to a `User Input Question`, pairing the `questionId` with the selected or entered `labels`.

## Execution Config
A thread's sticky execution defaults controlling how turns run: plan mode, reasoning effort, `Approval Mode`, model options, code mode, MCP isolation, and subagent behavior.

## Approval Mode
A single canonical permission policy (`SUPERVISED`, `AUTO_ACCEPT_EDITS`, `AUTO`, `FULL_ACCESS`) governing whether tool calls and file edits require user approval.

## Attachment
A user-supplied file or image staged into an isolated per-thread guest directory so any harness can read it by path during a turn.

## MCP Server Config
A stdio or HTTP Model Context Protocol server definition configured at the workspace level and optionally overridden per thread.

## Harness Descriptor
Metadata describing an available coding-agent harness: its canonical identifier, display name, installation status, supported `Approval Mode`s, reasoning levels, steering/plan capabilities, and model list.

## OAuth Login Session
A headless account authentication flow (`Browser` loopback PKCE or `PasteCode` / device code) driven by the bridge and surfaced to Compose UI via typed state and URL side effects without a terminal.

## Worktree
An isolated git working tree created for a thread from a repository and base branch (`WorktreeSpec`), allowing concurrent threads to edit files independently and be cleaned up on thread deletion.

## Git File Status
The working-tree state (`GitFileStatus` / `GitFileState`) of a modified, added, deleted, or untracked file inside a workspace or `Worktree`.

## Turn
A single user-initiated agent execution cycle within a thread—from prompt submission with its resolved **Execution Config**, **Attachment**s, and credentials through streaming **Transcript Content**, **Tool Call**s, and **User Input Question**s to completion or interruption.

## Account
A configured credential identity for a **Harness Descriptor**—backed either by an encrypted API key or an **OAuth Login Session** profile directory—used to resolve turn environment variables.
