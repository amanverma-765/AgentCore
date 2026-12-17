use std::path::{Path, PathBuf};
use tokio::process::Command;
use zeron_proto::{
    GitFileState, GitFileStatus, GitHistoryCommit, GitHistoryPage, GitHistoryRef,
    GitHistoryRefKind, Worktree, WorktreeSpec,
};

#[derive(serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct GitStatusOutput {
    pub branch: Option<String>,
    pub files: Vec<GitFileStatus>,
}

async fn run_git(repo_path: &str, args: &[&str]) -> Result<String, String> {
    let out = Command::new("git")
        .arg("-C")
        .arg(repo_path)
        .args(args)
        .output()
        .await
        .map_err(|e| format!("Failed to spawn git: {e}"))?;
    if !out.status.success() {
        let err = String::from_utf8_lossy(&out.stderr).trim().to_string();
        return Err(if err.is_empty() {
            format!("git {} failed with {}", args.join(" "), out.status)
        } else {
            err
        });
    }
    Ok(String::from_utf8_lossy(&out.stdout).into_owned())
}

fn map_xy(code: u8) -> GitFileState {
    match code {
        b'A' => GitFileState::Added,
        b'M' => GitFileState::Modified,
        b'D' => GitFileState::Deleted,
        b'R' => GitFileState::Renamed,
        b'C' => GitFileState::Copied,
        b'U' => GitFileState::Unmerged,
        b'?' => GitFileState::Untracked,
        b'T' => GitFileState::TypeChanged,
        _ => GitFileState::Unchanged,
    }
}

pub async fn status(repo_path: &str) -> Result<GitStatusOutput, String> {
    let raw = run_git(repo_path, &["status", "--porcelain=v1", "--branch", "-z"]).await?;
    let mut parts = raw.split('\0').filter(|s| !s.is_empty());
    let mut branch: Option<String> = None;
    let mut files = Vec::new();

    while let Some(entry) = parts.next() {
        if let Some(rest) = entry.strip_prefix("## ") {
            let b = rest.split("...").next().unwrap_or(rest).trim();
            if !b.is_empty() && !b.starts_with("HEAD (no branch)") && !b.starts_with("No commits yet on ") {
                branch = Some(b.to_string());
            } else if let Some(init) = b.strip_prefix("No commits yet on ") {
                branch = Some(init.to_string());
            }
            continue;
        }
        if entry.len() < 4 {
            continue;
        }
        let bytes = entry.as_bytes();
        let x = bytes[0];
        let y = bytes[1];
        let path = entry[3..].to_string();
        let (index, worktree) = if x == b'?' && y == b'?' {
            (GitFileState::Untracked, GitFileState::Untracked)
        } else {
            (map_xy(x), map_xy(y))
        };
        let old_path = if matches!(index, GitFileState::Renamed | GitFileState::Copied) {
            parts.next().map(ToString::to_string)
        } else {
            None
        };
        files.push(GitFileStatus {
            path,
            old_path,
            index,
            worktree,
        });
    }

    Ok(GitStatusOutput { branch, files })
}

pub async fn diff(repo_path: &str, path: Option<&str>) -> Result<String, String> {
    let mut args = vec!["diff", "HEAD"];
    if let Some(p) = path {
        args.push("--");
        args.push(p);
    }
    match run_git(repo_path, &args).await {
        Ok(d) => Ok(d),
        Err(_) => {
            // Repo may have no commits yet; fall back to working-tree diff.
            let mut fallback = vec!["diff"];
            if let Some(p) = path {
                fallback.push("--");
                fallback.push(p);
            }
            run_git(repo_path, &fallback).await
        }
    }
}

pub async fn history(repo_path: &str, limit: usize, cursor: Option<usize>) -> Result<GitHistoryPage, String> {
    let skip = cursor.unwrap_or(0);
    let skip_str = skip.to_string();
    let limit_plus_one = (limit.max(1) + 1).to_string();
    let fmt = "%H%x1f%P%x1f%s%x1f%an%x1f%ae%x1f%aI%x1f%D";
    let raw = run_git(
        repo_path,
        &[
            "log",
            "--skip",
            &skip_str,
            "-n",
            &limit_plus_one,
            &format!("--format={fmt}"),
        ],
    )
    .await
    .unwrap_or_default();

    let mut commits: Vec<GitHistoryCommit> = raw
        .lines()
        .filter(|l| !l.is_empty())
        .map(|line| {
            let cols: Vec<&str> = line.split('\x1f').collect();
            let sha = cols.first().copied().unwrap_or("").to_string();
            let parent_shas = cols
                .get(1)
                .copied()
                .unwrap_or("")
                .split_whitespace()
                .map(ToString::to_string)
                .collect();
            let subject = cols.get(2).copied().unwrap_or("").to_string();
            let author_name = cols.get(3).copied().unwrap_or("").to_string();
            let author_email = cols.get(4).copied().unwrap_or("").to_string();
            let authored_at = cols.get(5).copied().unwrap_or("").to_string();
            let refs = parse_refs(cols.get(6).copied().unwrap_or(""));
            GitHistoryCommit {
                sha,
                parent_shas,
                subject,
                author_name,
                author_email,
                authored_at,
                refs,
            }
        })
        .collect();

    let has_more = commits.len() > limit.max(1);
    if has_more {
        commits.truncate(limit.max(1));
    }
    let head_sha = commits.first().map(|c| c.sha.clone());
    let next_cursor = if has_more { Some(skip + commits.len()) } else { None };

    Ok(GitHistoryPage {
        commits,
        branch_tips: Vec::new(),
        head_sha,
        next_cursor,
        total_count: None,
        head_commit_count: None,
        comparison: None,
    })
}

fn parse_refs(raw: &str) -> Vec<GitHistoryRef> {
    raw.split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|token| {
            if let Some(rest) = token.strip_prefix("HEAD -> ") {
                GitHistoryRef {
                    kind: GitHistoryRefKind::Branch,
                    label: rest.to_string(),
                }
            } else if let Some(rest) = token.strip_prefix("tag: ") {
                GitHistoryRef {
                    kind: GitHistoryRefKind::Tag,
                    label: rest.to_string(),
                }
            } else if token.contains('/') {
                GitHistoryRef {
                    kind: GitHistoryRefKind::Remote,
                    label: token.to_string(),
                }
            } else {
                GitHistoryRef {
                    kind: GitHistoryRefKind::Branch,
                    label: token.to_string(),
                }
            }
        })
        .collect()
}

pub async fn worktree_create(spec: WorktreeSpec) -> Result<Worktree, String> {
    let suffix = spec
        .space_id
        .as_deref()
        .filter(|s| !s.is_empty())
        .map(ToString::to_string)
        .unwrap_or_else(|| uuid::Uuid::new_v4().simple().to_string()[..8].to_string());
    let branch = format!("agentcore/{suffix}");
    let repo_dir = Path::new(&spec.repo_path);
    let wt_dir: PathBuf = repo_dir.join(".agentcore-worktrees").join(&suffix);
    if let Some(parent) = wt_dir.parent() {
        tokio::fs::create_dir_all(parent)
            .await
            .map_err(|e| format!("Failed to create worktree parent dir: {e}"))?;
    }
    let wt_str = wt_dir.to_string_lossy().into_owned();
    run_git(
        &spec.repo_path,
        &["worktree", "add", "-b", &branch, &wt_str, &spec.base],
    )
    .await?;

    Ok(Worktree {
        repo_path: spec.repo_path,
        path: wt_str,
        branch,
        name: suffix,
        checkout_id: None,
    })
}

pub async fn worktree_delete(repo_path: &str, worktree_path: &str) -> Result<(), String> {
    run_git(repo_path, &["worktree", "remove", "--force", worktree_path]).await?;
    Ok(())
}

pub async fn worktree_list(repo_path: &str) -> Result<Vec<Worktree>, String> {
    let raw = run_git(repo_path, &["worktree", "list", "--porcelain"]).await?;
    let mut out = Vec::new();
    let mut cur_path: Option<String> = None;
    let mut cur_branch = String::new();

    for line in raw.lines().chain(std::iter::once("")) {
        if line.is_empty() {
            if let Some(path) = cur_path.take() {
                let name = Path::new(&path)
                    .file_name()
                    .and_then(|n| n.to_str())
                    .unwrap_or("")
                    .to_string();
                out.push(Worktree {
                    repo_path: repo_path.to_string(),
                    path,
                    branch: std::mem::take(&mut cur_branch),
                    name,
                    checkout_id: None,
                });
            }
            continue;
        }
        if let Some(p) = line.strip_prefix("worktree ") {
            cur_path = Some(p.to_string());
        } else if let Some(b) = line.strip_prefix("branch refs/heads/") {
            cur_branch = b.to_string();
        }
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn git_status_diff_history_and_worktree_lifecycle() {
        let tmp = std::env::temp_dir().join(format!("agentcore-git-test-{}", uuid::Uuid::new_v4()));
        std::fs::create_dir_all(&tmp).unwrap();
        let repo = tmp.to_string_lossy().into_owned();

        run_git(&repo, &["init"]).await.unwrap();
        run_git(&repo, &["config", "user.email", "test@example.com"]).await.unwrap();
        run_git(&repo, &["config", "user.name", "Test"]).await.unwrap();
        std::fs::write(tmp.join("hello.txt"), "one\n").unwrap();
        run_git(&repo, &["add", "hello.txt"]).await.unwrap();
        run_git(&repo, &["commit", "-m", "initial"]).await.unwrap();

        std::fs::write(tmp.join("hello.txt"), "one\ntwo\n").unwrap();
        let st = status(&repo).await.unwrap();
        assert_eq!(st.files.len(), 1);
        assert_eq!(st.files[0].worktree, GitFileState::Modified);

        let d = diff(&repo, Some("hello.txt")).await.unwrap();
        assert!(d.contains("+two"));

        let hist = history(&repo, 10, None).await.unwrap();
        assert_eq!(hist.commits.len(), 1);
        assert_eq!(hist.commits[0].subject, "initial");

        let wt = worktree_create(WorktreeSpec {
            repo_path: repo.clone(),
            base: "HEAD".to_string(),
            space_id: Some("wt1".to_string()),
        })
        .await
        .unwrap();
        assert_eq!(wt.branch, "agentcore/wt1");
        let list = worktree_list(&repo).await.unwrap();
        assert!(list.iter().any(|w| w.path == wt.path));

        worktree_delete(&repo, &wt.path).await.unwrap();
        let _ = std::fs::remove_dir_all(&tmp);
    }
}
