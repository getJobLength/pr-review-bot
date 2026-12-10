# Changelog

All notable changes to pr-review-bot. The project has no tagged releases yet; entries are grouped by pull request.
Format loosely follows [Keep a Changelog](https://keepachangelog.com/).

## Unreleased (open pull requests)

These are written up in [docs/STATUS.md](docs/STATUS.md), with a suggested merge order.

### Added
- **Prompt caching** (#12): Anthropic requests cache the tool and system prompt. The cost report prices cache writes
  and reads, which it previously billed at the full input price.
- **Concurrency limit** (#13): optional `max-concurrent` per provider (`ANTHROPIC_MAX_CONCURRENT`).
- **Static analysis** (#10): Checkstyle, PMD, SpotBugs and SARIF reports are matched to the lines a pull request adds.
  The results go to the model as context, and the ones the model did not already report are posted as findings
  attributed to the tool. Configured with `reviewbot.analysis.*` and `static_analysis` in `.reviewbot.yml`.
- **Learned team preferences** (#9): when someone replies to a finding and rejects it because of a team convention,
  the bot turns that into a learning. `@reviewbot learn: <rule>` adds one directly, `@reviewbot learnings` lists
  them and `@reviewbot forget <id>` removes one. Learnings are added to later reviews. They are stored as a JSON
  file, or, in GitHub Actions, in an issue labelled `reviewbot`.
- **Keyless authentication** (#8): the Actions workflow can use workload identity federation (GitHub OIDC) instead of
  an `ANTHROPIC_API_KEY` secret. See [docs/keyless-auth.md](docs/keyless-auth.md).
- Direct tests for the model-output parser, diff batching and changed-symbol extraction; `CHANGELOG.md` and
  `docs/STATUS.md`.

### Changed
- **Invalid API key or no credit** (#7): the review is skipped with a neutral check run and a workflow warning
  instead of failing the workflow. If another provider still produced results, they are posted.

## 2026-12-09

### Added
- **Auto-resolve** (#5): on incremental reviews, a model checks whether the bot's open comments on changed files
  were fixed, and the bot replies "✅ Addressed in &lt;commit&gt;".
- **Cost control** (#4): every review records its token usage and cost (shown in the summary's review details). A
  budget can be set per review, and routing sends small changes to a cheaper model and large or security-sensitive
  ones to a stronger one.
- **GitHub Actions mode** (#1): `java -jar pr-review-bot.jar github-event` reviews pull requests and answers comments
  without a server or GitHub App.
- **Conversational, CodeRabbit-style reviews** (#1):
  - walkthrough, sequence diagram, effort and risk estimate, and a "Summary by AI review" section in the description;
  - nitpicks and outside-diff remarks;
  - one-click suggestions and a "prompt for AI agents";
  - replies in threads, questions, and the commands `review`, `full review`, `pause`, `resume`, `summary`, `resolve`
    and `help`.
- **GitHub App support** for github.com and Enterprise Server, and the split into `review-core`, `bitbucket`,
  `github` and `app` modules.
- **Initial Bitbucket Cloud bot**:
  - webhook-driven reviews with incremental diffs;
  - a pluggable provider layer (Anthropic, OpenAI and OpenAI-compatible endpoints);
  - review strategies (single, fallback, ensemble with an optional judge);
  - repository guidelines in `.reviewbot.yml` and `REVIEWBOT.md`.

### Fixed
- Routing keeps fallback providers, and incremental reviews skip files that only came in with a merge of the target
  branch (#6).
- Reviews work on Claude Opus 5.5:
  - tool choice is `auto` with an instruction to call the tool;
  - malformed tool calls are retried;
  - an incomplete review is never marked green, and the check run keeps its findings (#3).
- Quoted and code mentions of `@reviewbot ignore` in a description no longer disable reviews.
