# pr-review-bot

A self-hostable AI pull-request reviewer for **Bitbucket Cloud** and **GitHub** (github.com and Enterprise Server, as a
GitHub App), in the spirit of CodeRabbit and Greptile, with a
pluggable multi-LLM provider layer (Anthropic, OpenAI and any OpenAI-compatible endpoint such as Gemini, Ollama,
OpenRouter, Azure OpenAI and vLLM).

On every new or updated pull request it:

1. fetches the PR, its diff (after the first review: **only the commits pushed since the last review**) and codebase
   context (full contents of changed files, repo guidelines, path-specific instructions, and related usages through
   the platform's code search),
2. asks one or more models for a **summary** (walkthrough, changes grouped by file cohort, sequence diagram, review
   effort estimate, risk, release-note highlights) and for **findings** (path, line, severity, category, explanation,
   optional suggested code),
3. checks that each finding points at a line in the diff (moving it to the nearest changed line), and sorts findings
   into **actionable inline comments**, **nitpicks** and **outside-diff remarks**,
4. posts **one summary comment** (updated in place on later runs), **inline comments** with one-click suggestions and a
   "prompt for AI agents", and writes a **"Summary by AI review"** section into the PR description. On GitHub the
   inline comments arrive together as one pull-request review, and an optional **check run** shows the result.

You can talk to it in the PR: reply in one of its threads to ask a question or push back, mention it with a question
(`@reviewbot why is this unsafe?`), or use commands such as `@reviewbot full review`, `@reviewbot pause` and
`@reviewbot resolve` (see [Conversations and commands](#conversations-and-commands)).

It also keeps track of what it costs (tokens and dollars per review, an optional budget per review, and routing of
small changes to a cheaper model; see [Cost control](#cost-control)) and, on later pushes, replies "✅ Addressed in
&lt;commit&gt;" to its own comments that the new commits fixed. What changed between versions is in
[CHANGELOG.md](CHANGELOG.md); [docs/STATUS.md](docs/STATUS.md) lists open work.

Tech: Java 21, Spring Boot 3.5, Maven (wrapper included), the official `anthropic-java` and `openai-java` SDKs,
Jackson, and virtual threads for parallel model calls.

---

## Quick start

```bash
cp .env.example .env            # fill in the tokens and keys
./mvnw verify                   # build and run the tests (no network or keys needed)
java -jar app/target/pr-review-bot.jar
```

On Windows use `mvnw.cmd`. The server listens on `:8080` with:

| Endpoint | Purpose |
|---|---|
| `POST /webhook/bitbucket` | Bitbucket webhook receiver (answers `202` right away and reviews in the background) |
| `POST /webhook/github` | GitHub App webhook receiver (same behaviour) |
| `GET /actuator/health` | Health check (plus `/actuator/health/liveness` and `/actuator/health/readiness`) |

Spring Boot does not read `.env` files on its own. Export the variables in your shell, use your IDE's run
configuration, or use Docker Compose (below).

### Try it on one PR from the command line

```bash
java -jar app/target/pr-review-bot.jar review --workspace my-team --repo my-repo --pr 42 --dry-run
java -jar app/target/pr-review-bot.jar review --platform github --owner my-org --repo my-repo --pr 42 --dry-run
```

`--platform` defaults to `bitbucket`; `--owner` and `--workspace` are the same option. For GitHub the CLI uses the App
credentials, or `REVIEWBOT_GITHUB_TOKEN` (a personal access token) if you don't want to set up the App locally.

`--dry-run` prints the summary and the inline comments instead of posting them. Without it the review is posted just
like the webhook flow would post it. Add `--force` to review a commit that was already reviewed.

---

## Bitbucket setup

### 1. Credentials

Choose **one** of these:

- **Access token (recommended).** Create a repository, project or workspace access token
  (*Repository settings → Access tokens*) with the scopes **`pullrequest:write`** and **`repository:read`**.
  `pullrequest:write` covers reading PRs and posting comments; `repository:read` covers the diff, file contents and
  code search. Comments show up under the token's bot identity. Set `BITBUCKET_ACCESS_TOKEN`.
- **API token + user.** Create an Atlassian API token for Bitbucket with the same scopes and set
  `BITBUCKET_USERNAME` (your Atlassian account email) and `BITBUCKET_API_TOKEN`. Comments show up as that user.

### 2. Webhook

*Repository settings → Webhooks → Add webhook*:

- **URL:** `https://<your-host>/webhook/bitbucket`
- **Secret:** a long random string, the same value as `BITBUCKET_WEBHOOK_SECRET`. Bitbucket signs each delivery with
  `X-Hub-Signature: sha256=<HMAC>`. The bot checks it in constant time and answers `401` when it does not match.
  Without a secret, every webhook is rejected unless you set `reviewbot.bitbucket.allow-unsigned-webhooks=true`
  (only for local experiments).
- **Triggers:** Pull Request → **Created**, **Updated**, **Comment created**.

Behaviour per event:

| Event | What happens |
|---|---|
| `pullrequest:created` | Review, unless the PR is a draft (`review.skip-drafts`) |
| `pullrequest:updated` | Review, unless that source commit was already reviewed (title or description edits don't trigger a new review) |
| `pullrequest:comment_created` | Commands (`@reviewbot review`, `full review`, `pause`, ...), questions mentioning the bot, and replies in the bot's threads (see [Conversations and commands](#conversations-and-commands)). The bot's own comments are ignored. |

At most one review per PR runs at a time. A request that arrives during a review runs right after it.

### 3. Code search (optional)

Related-usage context comes from Bitbucket code search (`/2.0/workspaces/{ws}/search/code`). It only works when code
search is enabled for the workspace. If it is not enabled the bot logs one line and carries on without that context.

---

## GitHub setup

Create a **GitHub App**, install it on your organization (or selected repositories), and give the bot its ID, private
key and webhook secret. The full walkthrough, including a ready-made app manifest, is in
[docs/github-app.md](docs/github-app.md). In short:

| Permission | Access | Why |
|---|---|---|
| Pull requests | Read & write | read PRs and diffs, post review comments |
| Contents | Read | file contents, `.reviewbot.yml`, code search |
| Issues | Read & write | the summary comment (PR conversation comments are issue comments) |
| Checks | Read & write | the optional "AI review" check run |
| Metadata | Read | required by GitHub |

Events: **Pull request**, **Issue comment**, **Pull request review comment**. Webhook URL:
`https://<your-host>/webhook/github`.

| Event | What happens |
|---|---|
| `pull_request` `opened`, `reopened`, `ready_for_review` | Review, unless the PR is a draft (`review.skip-drafts`) |
| `pull_request` `synchronize` (new commits) | Review, unless that head commit was already reviewed |
| `issue_comment` / `pull_request_review_comment` `created` | Commands, questions mentioning the bot, and replies in the bot's threads (see [Conversations and commands](#conversations-and-commands)); comments by bots are ignored |

The App authenticates with a short-lived RS256 JWT, exchanges it for an installation token per repository and caches
the token until shortly before it expires. For GitHub Enterprise Server set `GITHUB_API_URL=https://HOST/api/v3`.

GitHub code search only covers the default branch and has a low rate limit; when it fails, the bot carries on without
that context. To block merges on serious findings, set `reviewbot.github.check-run-fail-on: critical` and make the
"AI review" check required in branch protection.

---

### Run it from GitHub Actions (no server)

Copy [`.github/workflows/ai-review.yml`](.github/workflows/ai-review.yml) into a repository and either set up
[keyless auth](docs/keyless-auth.md) (recommended: no stored key, GitHub OIDC plus workload identity federation) or add
an `ANTHROPIC_API_KEY` repository secret. The workflow builds the bot and runs
`java -jar app/target/pr-review-bot.jar github-event`, which handles the current event like the webhook server would:
pull request pushes get an (incremental) review, and comments get commands, answers and thread replies. It posts as
`github-actions[bot]` using the job's `GITHUB_TOKEN`. Pull requests from forks and comments from people without write
access are skipped. Comment-triggered runs only start once the workflow file is on the default branch.

If the provider refuses the key (invalid, expired or revoked) or the account has no credit left, the bot posts nothing,
sets the check to neutral with "AI review skipped: API key invalid or out of credit", logs a workflow warning and exits
0, so the workflow stays green. Fix the secret or add credit, then push again or comment `@reviewbot review`.

## Configuration

All settings live under `reviewbot.*` in `application.yml` and are bound to `@ConfigurationProperties` records
(`ReviewBotProperties`, `BitbucketProperties`, `GitHubProperties`). The built-in
[`application.yml`](app/src/main/resources/application.yml) reads secrets from
environment variables. [`application-example.yml`](application-example.yml) documents every option. Copy it to
`config/application.yml`, which Spring Boot picks up automatically and Docker Compose mounts into the container.

You can override any value with an environment variable, for example `REVIEWBOT_REVIEW_MAXCOMMENTS=10`
(Spring relaxed binding).

### Providers

Providers are named, and the strategies refer to them by name:

```yaml
reviewbot:
  providers:
    claude-opus:  { type: anthropic, model: claude-opus-5-5,  api-key: ${ANTHROPIC_API_KEY:}, max-tokens: 16000 }
    claude-haiku: { type: anthropic, model: claude-haiku-5-5, api-key: ${ANTHROPIC_API_KEY:} }
    gpt:          { type: openai,    model: gpt-6.2-sol,      api-key: ${OPENAI_API_KEY:} }
    gemini:
      type: openai-compatible
      base-url: https://generativelanguage.googleapis.com/v1beta/openai/
      model: gemini-3.8-flash
      api-key: ${GEMINI_API_KEY:}
      strict: false
```

| `type` | How structured output is obtained |
|---|---|
| `anthropic` | Messages API with one tool whose `input_schema` is the requested schema, `tool_choice: auto` and an instruction to call it (current models reject a forced `tool_choice`), so the tool input is the JSON answer |
| `openai` | Chat Completions with `response_format: json_schema` (`strict` configurable) |
| `openai-compatible` | Same client with a custom `base-url`. Set `response-format: json_object` or `prompt` for servers that don't support JSON schema (many local Ollama models) |

Default model IDs (all overridable): `claude-opus-5-5` for reviews and `claude-haiku-5-5` for summaries
(`claude-sonnet-5-5` is a cheaper reviewer); OpenAI `gpt-6.2-sol` (also `gpt-6.2-astra`, `gpt-6-luna`; confirm the exact
IDs at <https://platform.openai.com/docs/models>, which lists them by slug); Gemini `gemini-3.8-flash` through the
OpenAI-compatible endpoint.

Providers are created on first use, so only the ones you reference need an API key. Every call is retried with
exponential backoff and jitter on 408/409/429/5xx and network errors (`reviewbot.retry.*`). The SDKs' own retries are
turned off. On accounts with low rate limits, set `max-concurrent` on a provider (for the built-in Claude providers,
`ANTHROPIC_MAX_CONCURRENT`): a large pull request is split into many batches that otherwise all start at once. Calls
beyond the limit wait for a free slot; a call waiting to be retried does not hold one.

### Strategies

```yaml
reviewbot:
  review:
    strategy: ensemble            # single | fallback | ensemble
    providers: [claude-opus, gpt, gemini]
    judge: claude-opus            # optional, ensemble only
  summary:
    strategy: fallback            # single | fallback
    providers: [claude-haiku, gemini]
```

- **single**: the first listed provider does the work.
- **fallback**: providers are tried in order and the first one that succeeds wins.
- **ensemble**: all providers review in parallel. Findings on the same file, within 3 lines of each other and with
  similar wording are merged. The merged finding keeps the highest severity and lists the models that agreed
  ("Reported by: claude-opus, gpt"). With a `judge`, one more call consolidates the merged list: it drops false
  positives and fixes line numbers. If the judge fails, the merged list is used. Members that fail are skipped.

Summaries and findings have separate provider settings. A cheap fast model can write the summary while a strong one
(or an ensemble) reviews.

### Review tuning

| Key | Default | Meaning |
|---|---|---|
| `review.min-severity` | `nit` | Findings below this are dropped: `critical` \| `major` \| `minor` \| `nit` |
| `review.inline-min-severity` | `minor` | Findings at or above this become inline comments; lower ones are listed as nitpicks in the summary |
| `review.max-comments` | `25` | Cap on inline comments per run (most severe first) |
| `review.max-nitpicks` | `30` | Cap on nitpicks listed in the summary |
| `review.profile` | `chill` | `chill`: clear problems only; `assertive`: also naming, tests, docs and style (repos can override) |
| `review.incremental` | `true` | After the first review, review only the commits pushed since the last review |
| `review.auto-resolve` | `true` | On incremental reviews, ask a model whether the bot's open comments on changed files are fixed; if so, reply "✅ Addressed in &lt;commit&gt;" and resolve the thread. In GitHub Actions the default `GITHUB_TOKEN` is refused when resolving threads ("Resource not accessible by integration"), so there the bot only replies |
| `review.resolve-providers` | summary providers | Providers for that check (a cheap model is enough) |
| `review.mention` | `@reviewbot` | How people address the bot in comments |
| `summary.update-description` | `true` | Write the "Summary by AI review" section into the PR description |
| `summary.sequence-diagrams` | `true` | Ask for a Mermaid sequence diagram (rendered on GitHub only) |
| `chat.enabled` | `true` | Answer questions in the bot's threads and when mentioned |
| `chat.providers` | review providers | Providers for answers, tried in order |
| `review.max-diff-tokens-per-batch` | `24000` | Files are batched by this budget and batches run in parallel. Bigger files are truncated |
| `review.line-snap-distance` | `5` | A finding on a line outside the diff moves to the nearest changed line within this distance; otherwise it is dropped |
| `review.ignore` | lockfiles, minified, maps, build output, generated, images, archives | Glob list; replaces the built-in list when set |
| `review.post-inline` | `true` | `false` lists all findings in the summary comment instead |
| `review.marker-style` | `html-comment` | How the bot tags its own comments: `<!-- reviewbot:... -->` or `[//]: # (reviewbot:...)` |
| `context.full-files` | `true` | Send the full post-change content of changed files (line-numbered, `max-file-tokens` each) |
| `context.code-search` | `true` | Look up usages of changed functions and types (`max-search-symbols`, `max-search-results-per-symbol`) |
| `context.max-context-tokens` | `24000` | Budget for all extra context in one batch |

### Cost control

Every model response's token usage is recorded, and the summary's review details show the cost, for example
`Cost: $0.0421 (12,345 input + 2,345 output tokens; claude-opus-5-5 ×3, claude-haiku-5-5)`. Prices come from
`reviewbot.cost.prices` (USD per million tokens, keyed by model id; defaults in `application.yml` with their sources).

| Key | Default | Meaning |
|---|---|---|
| `cost.routing.enabled` | `false` | Pick the review models by size and risk |
| `cost.routing.small-max-lines` / `small-providers` | `150` / `claude-sonnet` | Changes up to this many changed lines |
| `cost.routing.large-min-lines` / `large-providers` | `800` / `claude-opus` | Changes from this many lines, or touching `risky-paths` |
| `cost.routing.risky-paths` | security, auth, crypto, DB migrations | Globs that always get the large providers |
| `cost.max-per-review` | none | USD budget per review: above the estimate the small providers are used; if they are still over, the review is skipped |

Anthropic requests use **prompt caching**: the tool definition and system prompt (instructions, repository guidelines)
are marked cacheable, so a retry, or another review of the same repository within five minutes (a push of fixes, a
comment command), reads them at a tenth of the input price. Cache writes cost 1.25 times the input price, and both are
priced that way in the cost report ("12,345 input (6,000 from cache) + ..."). The per-batch diff is never cached,
because it differs on every call, and the batches of one review start together, so they do not share a cache entry.

Medium-sized changes use `review.providers`. The GitHub Actions workflow turns routing on.

### Static analysis

The bot can combine the model's review with the results of Checkstyle, PMD, SpotBugs or any tool that writes SARIF
(Semgrep, CodeQL, ESLint, detekt, ...). It does not run the tools itself: run them in your build before the review and
point the bot at the reports.

- Results are matched to the files of the diff (absolute paths, workspace paths and source-root paths all work) and kept
  only on lines the pull request adds or changes.
- They are given to the model as context for the files they belong to, so it can build on them instead of repeating them.
- Results the model did not already report (same file and category, within 2 lines) are posted as findings, labelled
  with the tool and rule, up to `max-findings`. Results below `min-severity` only reach the model.
- "Review details" in the summary says how many results each tool had and what happened to them.

| `reviewbot.analysis.*` | Default | |
|---|---|---|
| `reports` | empty (off) | Comma-separated globs relative to `root`, for example `**/target/checkstyle-result.xml,**/target/pmd.xml,**/target/spotbugsXml.xml,**/*.sarif` (`REVIEWBOT_ANALYSIS_REPORTS`) |
| `root` | `GITHUB_WORKSPACE`, else the working directory | Where to look (`REVIEWBOT_ANALYSIS_ROOT`) |
| `min-severity` | `minor` | Lowest severity posted |
| `max-findings` | `20` | Most tool results posted per review |
| `enabled` | `true` | |

Severities: Checkstyle errors are minor and warnings nits; PMD priority 1-2 is major, 3 minor, 4-5 nit; SpotBugs
priority 1 is major, 2 minor, 3 nit; SARIF `error` is major, `warning` minor, `note` nit. A repository can tune this in
`.reviewbot.yml`:

```yaml
static_analysis:
  enabled: true
  min_severity: major
  ignore_rules: [MagicNumber, "PMD:LongVariable"]   # rule, or tool:rule
```

The GitHub Actions workflow has a commented-out step for this. Run analyzers only on `pull_request` events: comment
events check out the default branch, so their reports would describe other code. Reports from a pull request's own
code are untrusted input; the parser disables XML entities and DTDs and skips files over 20 MB.

### Repository guidelines

Put a `.reviewbot.yml` and/or `REVIEWBOT.md` in the repository:

```yaml
# .reviewbot.yml
profile: assertive                  # or chill (default from review.profile)
instructions: |
  We use constructor injection only; flag field injection.
  Public REST endpoints must validate input with Bean Validation.
ignore:
  - "docs/**"
  - "**/*.snap"
path_instructions:                  # extra rules for matching files (glob)
  - path: "src/main/java/**/*Controller.java"
    instructions: Check authorization and input validation on every endpoint.
  - path: "**/*Test.java"
    instructions: Tests must not sleep; use Awaitility.
auto_review:                        # when automatic reviews run (commands always work)
  enabled: true
  base_branches: ["main", "release/.*"]   # regular expressions; empty = all
  ignore_title_keywords: ["WIP", "DO NOT REVIEW"]
```

The keys may also sit under a `reviews:` section. `REVIEWBOT.md` is used verbatim as instructions. Both files are read
from the PR's **destination** commit, so a pull request cannot change the rules it is reviewed against. The prompts
also tell the models to treat PR content as untrusted data.

### Conversations and commands

Comment on the pull request (or in a review thread) mentioning the bot:

| Comment | What happens |
|---|---|
| `@reviewbot review` | Reviews the commits since the last review (everything if nothing is new) |
| `@reviewbot full review` | Reviews all changes from scratch |
| `@reviewbot pause` / `@reviewbot resume` | Stops or restarts automatic reviews on this PR (stored in the summary comment) |
| `@reviewbot summary` | Regenerates the "Summary by AI review" section in the PR description |
| `@reviewbot resolve` | Resolves the bot's open review threads |
| `@reviewbot help` | Lists the commands |
| `@reviewbot learn: <rule>` | Remembers a team preference for all later reviews of this repository |
| `@reviewbot learnings` | Lists what the bot learned, with ids |
| `@reviewbot forget <id>` | Removes a learning |
| `@reviewbot <question>` | Answers using the diff, the latest review and the PR |
| any reply in a bot thread | Answers in the thread, with the file's diff and surrounding code as context |
| `@reviewbot ignore` in the PR description | No automatic reviews for this PR |
| `@reviewbot summary` in the PR description | Marks where the summary section goes (otherwise it is appended) |

#### Learning team preferences

When someone replies to one of the bot's findings and rejects it because of how the team works ("we don't do it this
way", "won't fix, we use generated SQL here"), the chat model also writes that preference down as a general rule. The bot
confirms it in its reply ("📝 Learned `L3f2a1c`: ...") and adds it to the instructions of every later review and chat
in the repository. `@reviewbot learn: <rule>` adds one directly. Learnings can be limited to a path glob, and
`@reviewbot forget <id>` removes one.

| `reviewbot.learnings.*` | Default | |
|---|---|---|
| `store` | `file` | `file`: JSON per repository under `dir` (mount it as a volume in Docker). `host`: a note on the code host; on GitHub an issue titled "Review bot learnings" with the label `reviewbot`, which people can read and edit, one learning per line. `none`: off |
| `dir` | `data/learnings` | Directory for the `file` store |
| `max-in-prompt` | `40` | Most recent learnings added to a prompt |
| `from-replies` | `true` | Learn from replies that reject a finding (not only from `learn:`) |

The GitHub Actions workflow uses the `host` store, because the runner's disk is discarded after each job; it needs only
the `issues: write` permission the workflow already has. Bitbucket has no `host` store yet; use `file` there. Reactions
such as 👎 are not used: GitHub does not send events for them. Learnings become review instructions, so anyone who can teach the
bot can steer its reviews: the workflow only accepts comments from owners, members and collaborators, and every learning
is visible (in the issue, or with `@reviewbot learnings`) and can be removed.

Quoted text and code in a comment are not treated as commands. The bot's own comments carry hidden markers, so it never
answers itself.

---

## Self-hosting with Docker

```bash
cp .env.example .env                                   # fill in
cp application-example.yml config/application.yml      # optional
docker compose up -d --build
docker compose logs -f
```

The image is multi-stage: Temurin 21 JDK to build, Temurin 21 JRE to run, as a non-root user, with Spring Boot's
layered jar and a health check. One-off CLI review in the container:

```bash
docker compose run --rm reviewbot review --platform github --owner my-org --repo my-repo --pr 42 --dry-run
```

For the GitHub App, save the private key as `config/github-app.pem` (mounted read-only) and set
`GITHUB_APP_PRIVATE_KEY_PATH=/app/config/github-app.pem`.

Bitbucket Cloud and GitHub have to be able to reach the webhook URL. Put the bot behind a reverse proxy with TLS, or use a tunnel
while testing.

---

## Architecture

```
dev.reviewbot
├── bitbucket   BitbucketClient (REST 2.0, redirects, paging), WebhookController, WebhookSignatureVerifier
├── diff        DiffParser (unified diff → files/hunks/lines), DiffRenderer, LineValidator, PathFilter
├── context     ContextProvider SPI, changed-files and code-search providers, ContextAssembler, RepoGuidelinesLoader
├── llm         LlmProvider, Anthropic/OpenAI SDK providers, Retrying/Fallback wrappers, ProviderRegistry
├── review      ReviewEngine, strategies (single/fallback/ensemble + FindingMerger), prompts, schemas,
│               ReviewPublisher, CommentFormatter, ReviewService (async + per-PR serialization)
└── cli         CliRunner (review --workspace --repo --pr [--dry-run])
```

Extension points (all Spring beans):

- **`ContextProvider`**: register a bean and its snippets are added to every batch, by priority, within the context
  budget. This is where a Greptile-style retriever would plug in.
- **`LlmProviderFactory`**: replace it to add other backends (Bedrock, Vertex, ...).
- **`PullRequestHost`**: a code host (read PR/diff/files/comments, post summary and inline comments, publish status).
- **`LlmProvider`**: `JsonNode completeJson(String system, String user, JsonSchema schema)`.

## Development

```bash
./mvnw verify        # 80+ unit and integration tests, no network
```

The tests cover the diff parser and line validation, webhook signatures, ensemble merge and dedupe, retries and
fallback, config binding (including `application-example.yml`), the Bitbucket and GitHub clients
(MockRestServiceServer), GitHub App JWT signing and the installation-token cache, review/check-run payloads, the real
SDK clients against a local HTTP server, both webhook endpoints with the full Spring context, the CLI, and end-to-end
reviews with a fake model against mocked Bitbucket and GitHub APIs.

## Roadmap

- **Embeddings index** (Greptile-style): index the repository (chunks + embeddings, maybe a code graph) per default
  branch, keep it current on push webhooks, and retrieve semantically related code through a `ContextProvider`.
- **Learnings** and **static analysis** are in open pull requests (see [docs/STATUS.md](docs/STATUS.md)). Next steps
  there: learnings for Bitbucket (a repository-level note), and running analyzers in the bot instead of only reading
  their reports.
- **Generate docstrings / unit tests** commands that open a follow-up PR.
- **Bitbucket Data Center / Server** support (REST 1.0 API, different auth and webhook formats).
- **Code Insights reports**: publish findings as a Bitbucket Code Insights report with annotations, as an alternative
  to comments, and optionally a merge check.
- Per-repo strategy overrides, persistent state (database) for multi-instance deployments, a concurrency limit for
  model calls.

## Known limitations

- Reviewed-commit tracking and per-PR locking are in memory. Run **one instance**. After a restart, the commit hash in
  the summary comment still prevents duplicate reviews.
- Token budgets are estimated (~4 characters per token), not counted exactly.
- `suggestion` blocks are posted as a fenced block with the `suggestion` language tag. GitHub turns single-line ones
  into one-click "Commit suggestion" buttons (they replace only the commented line). If Bitbucket does not, they
  display as ordinary code blocks.
- GitHub code search returns fragments without line numbers and only for the default branch.
- Bitbucket does not render `<details>` or Mermaid, so the summary there uses plain sections and has no diagram.
- Auto-resolve only replies "Addressed in &lt;commit&gt;"; people resolve the threads. (The Actions `GITHUB_TOKEN` cannot
  resolve review threads, and resolving was kept off on purpose so no extra permissions are needed.)
- Bitbucket Cloud support is covered by tests against mocked API responses but has not been run against a live
  workspace yet.
- After a force push, incremental diffs may include more than the new commits (GitHub compares from the merge base)
  or be unavailable; the bot then reviews all changes.
