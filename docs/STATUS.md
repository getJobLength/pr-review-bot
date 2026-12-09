# Status (2026-12-09)

This is a snapshot of open work, written for the repository owner. None of the open pull requests have been
reviewed by the bot itself, because the Anthropic API key has expired. Each one passes `./mvnw clean verify`. All of
them together also merge cleanly on `main` and pass the full suite (160 tests).

## Open pull requests

| PR | What it does | Depends on |
| --- | --- | --- |
| [#7](https://github.com/getJobLength/pr-review-bot/pull/7) Skip quietly when the API key is invalid or out of credit | An invalid key, missing credit or refused access skips the review with a neutral check run and a workflow warning, instead of failing the workflow. If another provider still produced findings, they are posted. | none |
| [#8](https://github.com/getJobLength/pr-review-bot/pull/8) Keyless auth | The Actions workflow can authenticate with GitHub OIDC and workload identity federation instead of an `ANTHROPIC_API_KEY` secret. It falls back to the key when the federation variables are not set. | none |
| [#9](https://github.com/getJobLength/pr-review-bot/pull/9) Learn team preferences | Learns team conventions from replies that reject a finding, and from `@reviewbot learn: <rule>`. Adds `learnings` and `forget <id>`. Learnings are added to later reviews. In Actions they are stored in an issue labelled `reviewbot`. | none |
| [#10](https://github.com/getJobLength/pr-review-bot/pull/10) Static analysis | Reads Checkstyle, PMD, SpotBugs and SARIF reports. Keeps only results on lines the PR adds, gives them to the model, and posts the ones the model missed, attributed to the tool. Off until `REVIEWBOT_ANALYSIS_REPORTS` is set. | none |
| This PR: docs, changelog and tests | Adds `CHANGELOG.md` and this file, refreshes the README introduction, roadmap and limitations, and adds direct tests for the model-output parser, diff batching and symbol extraction. | none |

## Suggested merge order

1. **#7** first. Until there is a working key, every bot run then ends neutral instead of red.
2. **#8**, if you want keyless auth (see below). Otherwise it can wait; it changes nothing while the variables are
   unset.
3. **#9**, then **#10**. They are independent, but #9 changes how the bot behaves in conversations, so it is worth
   trying first.
4. **This PR** last, so its links to the other PRs read correctly once they are in. It works in any order, though.

Each PR merges cleanly on `main`, in any order. After a merge, GitHub may still show "Update branch" on the others;
that is only a clean merge of `main`.

## What you need to do

- **Give the bot model access again.** Choose one:
  - **New API key.** Create a key in the Claude Console and save it as the repository secret `ANTHROPIC_API_KEY`
    (Settings, then Secrets and variables, then Actions). Make sure the workspace has credit.
  - **Keyless (after #8).** Follow [keyless-auth.md](keyless-auth.md) (on the #8 branch until it merges):
    1. In the Console, connect a GitHub Actions workload with the subject prefix `repo:getJobLength/pr-review-bot:`
       and the claim `repository_owner = getJobLength`.
    2. Add the repository variables `ANTHROPIC_FEDERATION_RULE_ID` and `ANTHROPIC_ORGANIZATION_ID`.
    3. Delete the old secret if you like.
- **Re-run the bot on the open PRs**, if you want its review before merging: push a commit, or comment
  `@reviewbot full review` (comment commands only work once the workflow is on `main`, which it is).
- **Learnings (after #9):** the first learning in Actions creates a `reviewbot` label and an issue titled "Review bot
  learnings". You can edit or close that issue; closed still counts, and deleting a line forgets that learning.
- **Static analysis (after #10):** add your analyzers to the build and uncomment the "Static analysis" step and
  `REVIEWBOT_ANALYSIS_REPORTS` in `.github/workflows/ai-review.yml`. This repository has no Checkstyle, PMD or
  SpotBugs configuration yet.
- **Bitbucket:** skipped for now, at your request. When you want it live, follow the Bitbucket setup in the README
  (an access token or API token, a webhook, and a public URL for the server).

## Known limitations

- **Auto-resolve only replies** "✅ Addressed in &lt;commit&gt;". People still resolve the threads (your choice: it
  needs no extra permissions, and the Actions token cannot resolve threads anyway).
- **Keyless auth has not been tried live.** It follows the SDK's documented environment variables, and the workflow
  logic is checked by reading it, but no Console federation rule existed to test against.
- **Learnings:**
  - 👎 reactions are not used, because GitHub sends no events for reactions.
  - Bitbucket has no issue-based store yet (use the `file` store).
  - Anyone who can comment with write access can add a learning; every learning is visible and can be removed.
- **Static analysis** reads reports; it does not run tools. On comment-triggered runs the checkout is `main`, so
  analyzers should only run on `pull_request` events.
- **State is in memory** (reviewed commits, locks). Run one server instance. The summary comment's commit marker
  prevents duplicate reviews after a restart.
- **Bitbucket Cloud** is tested against mocked API responses, not a live workspace.
- **Token counts for budgets** are estimates (about 4 characters per token). Costs reported after a review use the
  real usage numbers.
