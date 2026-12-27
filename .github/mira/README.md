# Mira Automated PR Reviewer (Coarena `gpt-6-2-sol`)

Isolated automated Pull Request code review setup for **SA-San49/Hikaru** using [Mira](https://github.com/miracodeai/mira) (`ghcr.io/miracodeai/mira:latest`) in GitHub Actions, backed by the [Coarena Model API](https://coarena.ai/docs) running free-tier `gpt-6-2-sol` at `high` reasoning effort.

Everything is strictly isolated inside:
- `.github/mira/` (configuration, registries, proxy, review poster, rules, tests)
- `.github/workflows/mira-pr-review.yml` (thin Actions trigger)

No root `AGENTS.md`, `.mira.yaml`, source files, Gradle configs, or existing workflows are modified.

## Setup

1. **Accept Coarena Model API terms** once in your Coarena dashboard (otherwise calls fail with `403 model_api_terms_required`).
2. **Create a personal Coarena API key** with scopes `inference:write` (required) and `inference:read` (for `/api/v1/limits` pre-flight).
3. **Add the GitHub Actions secret** named `COARENA_API_KEY`:
   - UI: **Settings → Secrets and variables → Actions → New repository secret**
   - CLI: `gh secret set COARENA_API_KEY --repo SA-San49/Hikaru`
4. **Verify Actions permissions**: **Settings → Actions → General → Workflow permissions** must allow workflows to write PRs/issues (the workflow itself requests least-privilege `contents: read`, `pull-requests: write`, `issues: write`, `checks: write`).
5. **Merge this PR to `main`**. Once merged:
   - Automatic `pull_request` reviews run on opened/updated/reopened/ready-for-review PRs (skipping docs/Weblate/assets).
   - Manual `/mira review` PR comments (`issue_comment`, restricted to `OWNER`, `MEMBER`, `COLLABORATOR`) activate once the workflow exists on `main`.
   - Manual `workflow_dispatch` accepts `pr_number` and `max_concurrent` (`1` or `2`).

## Secret Rotation

Coarena personal API keys expire after **30, 90, or 365 days**. When a key expires or is revoked, the proxy writes `/tmp/coarena-auth-error.json` and the sticky Walkthrough comment surfaces a clear notice.

To rotate:
1. Generate a replacement key on Coarena (`inference:write` + `inference:read`).
2. Update `COARENA_API_KEY` in **Settings → Secrets and variables → Actions** (or `gh secret set COARENA_API_KEY`).
3. Re-run the review via `/mira review` or `workflow_dispatch`.

## Architecture & Security Guarantees

- **Base-branch config staging**: The workflow stages `mira.yaml`, `models.json`, `providers.json`, `coarena_proxy.py`, and `post_review.py` from `origin/<base_ref>:.github/mira/` into `/tmp/mira-cfg/` (falling back to the workspace copy only during the initial setup PR before merge) so untrusted PRs cannot alter reviewer rules or proxy behavior.
- **Secret isolation**: `COARENA_API_KEY` is scoped strictly to the pre-flight and proxy steps. Mira runs inside Docker with only an ephemeral masked `MIRA_PROXY_TOKEN` validated via `hmac.compare_digest`.
- **Rate-limit & billing protection**:
  - Repo-wide concurrency group `mira-coarena-review-queue` with `cancel-in-progress: false` (never aborts active calls mid-flight).
  - Proxy `BoundedSemaphore` (default `1`, clamped `1..2`) + 60s sliding-window pacer (`24 RPM`, `2.5s` min spacing).
  - Explicit `max_tokens: 12288` cap (mitigating Mira #232 and preventing Coarena's un-capped timeout charges).
  - HTTP-200 newline-padding handler strips padding and routes body-embedded errors through identical retry/breaker logic.
  - Immediate circuit breakers on `insufficient_quota` (resets `00:00 UTC`), `x-should-retry: false`, and `401`/`402`/`403` auth/terms errors.
  - Sensitive files (`.env*`, `local.properties`, keystores, logs) are excluded from diffs because Coarena retains API traffic for licensed datasets.
- **Known Mira quirks mitigated**:
  - `#232`: explicit `max_tokens: 12288`.
  - `#233–#235`: off-diff / file-level / 422-fallback findings routed into the sticky Walkthrough comment.
  - `#253`: PR `mergeable == false` surfaces an explicit conflict warning.
  - `#319`: serialized via Actions concurrency group + proxy semaphore + `max_concurrent_chunks: 1`.
  - `Dockerfile` entrypoint defaults to `mira serve`, so the workflow passes `--entrypoint mira`.

## Sizing & Tuning

| Parameter | Value | Notes |
| --- | --- | --- |
| Primary / Security model | `gpt-6-2-sol` | Free tier, 1.05M context, `high` reasoning |
| Indexing model | `deepseek-v4-1-flash-1017` | Free tier, 1M context |
| Fallback model | `gpt-6-1-sol` | Free tier, 1.05M context |
| `filter.max_files` | `300` | Matches CodeRabbit OSS ceiling (100–300) |
| `review.max_diff_size` | `500000` | Priority-ranked file selection above cap |
| `review.max_file_size` | `65000` | Per-file diff cap |
| `review.max_chunks_per_review` | `16` | Within Mira's validated `1..20` range |
| `review.max_concurrent_chunks` | `1` | Strictly serialized for Coarena |
| `llm.request_timeout` | `360s` | Generous timeout for `high` reasoning |
| `filter.confidence_threshold` | `0.72` | Per-category overrides: security `0.78`, bug `0.66`, race `0.68`, leak `0.68`, perf `0.72` |
| `filter.max_comments` | `15` | Minimum severity: `suggestion` (nitpicks dropped) |

**Estimated calls per PR**:
- Small/typical PR (5–20 files, 1–2 chunks): ~4–14 upstream calls (1–2 chunks + agentic hops + security pass + self-critique + walkthrough).
- Large PR (100–300 files, 8–16 chunks): ~40–120 upstream calls (serialized within the 55-minute timeout; bounded by daily free quota resetting `00:00 UTC`).

## Local Unit Tests

```bash
python3 -m unittest discover -s .github/mira/tests -v
```

## Skip / Pause Controls

- Add label **`mira:pause`** to a PR to pause reviews.
- Include **`[skip mira]`** or **`[mira skip]`** in a commit message or PR title to skip an automatic `pull_request` review.
- If Sourcery-AI or CodeRabbit are also enabled on the repo, you may optionally pause them to reduce duplicate review comments.

## Authoritative References

- Mira: https://github.com/miracodeai/mira · https://docs.miracode.ai/configuration/global-config · https://docs.miracode.ai/security
- Coarena: https://coarena.ai/docs · https://coarena.ai/developers · https://coarena.ai/privacy
- GitHub REST & Actions Security: https://docs.github.com/rest/pulls/reviews · https://docs.github.com/actions/security-guides/using-secrets-in-github-actions

## Uninstall (Two Items)

1. Delete `.github/mira/` and `.github/workflows/mira-pr-review.yml`.
2. Delete the `COARENA_API_KEY` secret in **Settings → Secrets and variables → Actions**.
