# Running pr-review-bot as a GitHub App

The bot talks to GitHub as a **GitHub App**: it has its own identity (`<app-name>[bot]`), fine-grained permissions,
and short-lived installation tokens, and it is not tied to a person's account. This guide registers the App, installs
it on your organization and connects the bot to it.

## 1. Prerequisites

- The bot running somewhere GitHub can reach over HTTPS, for example `https://reviewbot.example.com`. During testing a
  tunnel (Cloudflare Tunnel, ngrok, smee.io) to `localhost:8080` works.
- A long random webhook secret, for example from `openssl rand -hex 32`.
- Organization owner rights (or App manager rights) to register and install the App.

## 2. Register the App

### Option A: from the manifest (quickest)

GitHub can create an App from a manifest. Save the HTML below as `create-app.html`, replace the two URLs and the
organization name, open it in a browser while signed in to GitHub and press the button. GitHub shows the settings for
confirmation and then creates the App.

```html
<form action="https://github.com/organizations/YOUR-ORG/settings/apps/new" method="post">
  <input type="hidden" name="manifest" id="manifest">
  <button type="submit">Create pr-review-bot GitHub App</button>
</form>
<script>
  document.getElementById("manifest").value = JSON.stringify({
    "name": "pr-review-bot",
    "url": "https://github.com/YOUR-ORG",
    "description": "Self-hosted AI pull-request reviewer",
    "public": false,
    "hook_attributes": {
      "url": "https://reviewbot.example.com/webhook/github",
      "active": true
    },
    "redirect_url": "https://github.com/YOUR-ORG",
    "default_permissions": {
      "pull_requests": "write",
      "contents": "read",
      "issues": "write",
      "checks": "write",
      "metadata": "read"
    },
    "default_events": [
      "pull_request",
      "issue_comment",
      "pull_request_review_comment"
    ]
  });
</script>
```

For a personal account use `https://github.com/settings/apps/new` as the form action. App names are unique across
GitHub, so pick another name if `pr-review-bot` is taken.

After you confirm, GitHub redirects to `redirect_url` with a `code` parameter. The bot does not use that code; you
generate the private key on the App's settings page instead (step 3).

A manifest cannot carry your own webhook secret. After creating the App, open
*Settings → Developer settings → GitHub Apps → your app → General*, set **Webhook secret** and save.

### Option B: by hand

*Organization settings → Developer settings → GitHub Apps → New GitHub App*:

| Field | Value |
|---|---|
| GitHub App name | `pr-review-bot` (or any free name) |
| Homepage URL | your repository or intranet page |
| Webhook → Active | on |
| Webhook URL | `https://reviewbot.example.com/webhook/github` |
| Webhook secret | the random secret from step 1 |
| Where can this GitHub App be installed? | Only on this account |

**Repository permissions**

| Permission | Access | Used for |
|---|---|---|
| Pull requests | Read and write | PR details, diff and files, review comments |
| Contents | Read-only | file contents at the head commit, `.reviewbot.yml` / `REVIEWBOT.md`, code search |
| Issues | Read and write | the summary comment (comments on the PR conversation are issue comments) |
| Checks | Read and write | the "AI review" check run (optional; set `reviewbot.github.check-run: false` to skip it) |
| Metadata | Read-only | mandatory for every App |

**Subscribe to events:** Pull request, Issue comment, Pull request review comment.

## 3. Collect the credentials

On the App's *General* page:

1. Note the **App ID** (a number). The **Client ID** also works as the JWT issuer.
2. Under *Private keys* press **Generate a private key**. A `.pem` file is downloaded. Keep it secret; anyone with it
   can act as the App. You can generate a second key to rotate and delete the old one afterwards.

## 4. Configure the bot

```bash
GITHUB_APP_ID=123456
GITHUB_APP_PRIVATE_KEY_PATH=/app/config/github-app.pem   # or GITHUB_APP_PRIVATE_KEY with the PEM content
GITHUB_WEBHOOK_SECRET=<the webhook secret>
# GitHub Enterprise Server only:
# GITHUB_API_URL=https://github.example.com/api/v3
```

With Docker Compose, copy the key to `config/github-app.pem`. The folder is mounted read-only into the container and
both `.gitignore` and `.dockerignore` exclude `*.pem`. When you pass the PEM through an environment variable instead,
newlines may be written as literal `\n`.

Also set at least one model provider key (`ANTHROPIC_API_KEY`, `OPENAI_API_KEY`, ...). See the main README.

Restart the bot. On *Advanced → Recent Deliveries* in the App settings you can redeliver the `ping` event; the bot
answers `200 {"status":"pong"}`. A `401` means the webhook secret does not match.

## 5. Install the App

*App settings → Install App → your organization → Install*, then choose **All repositories** or **Only select
repositories**. Repositories can be added or removed later under *Organization settings → GitHub Apps*.

The bot finds the installation for each repository on its own: from the `installation.id` in webhook payloads, or
through `GET /repos/{owner}/{repo}/installation`. It exchanges a JWT for an installation token
(`POST /app/installations/{id}/access_tokens`) and caches the token until five minutes before it expires (tokens
last one hour).

## 6. Try it

- Open a pull request (or mark a draft *Ready for review*). Within a minute or two you should see:
  - a summary comment on the conversation tab (walkthrough, changes table, sequence diagram, effort estimate,
    nitpicks, review details), edited in place on later pushes,
  - one review with inline comments, using ```` ```suggestion ```` blocks where the model proposed code,
  - a "Summary by AI review" section added to the PR description,
  - an **AI review** check on the head commit.
- Push new commits: only the new commits are reviewed. Commits that were already reviewed are skipped.
- Reply to one of the bot's comments with a question, or comment `@reviewbot <question>`, and it answers.
- Comment `@reviewbot review`, `@reviewbot full review`, `@reviewbot pause`, `@reviewbot resume`,
  `@reviewbot resolve` or `@reviewbot help` on the PR.
- From the command line, without posting anything:

  ```bash
  java -jar app/target/pr-review-bot.jar review --platform github --owner YOUR-ORG --repo some-repo --pr 12 --dry-run
  ```

  This uses the App credentials, or `REVIEWBOT_GITHUB_TOKEN` (a fine-grained personal access token with the same
  repository permissions) if you'd rather not configure the App locally.

## 7. Optional: block merges on serious findings

Set `reviewbot.github.check-run-fail-on: critical` (or `major`). The check run then concludes `failure` when the review
contains findings at or above that severity. Mark **AI review** as a required status check in branch protection or a
ruleset. With the default `none`, the check is `success` when there are no findings and `neutral` otherwise.

## Troubleshooting

| Symptom | Cause |
|---|---|
| Webhook deliveries show `401` | `GITHUB_WEBHOOK_SECRET` differs from the App's webhook secret |
| Log: `installation lookup ... is the app installed on this repository?` | The App is not installed on that repository |
| Log: `GitHub 403 ... Resource not accessible by integration` | A permission is missing, or the organization has not accepted a permission change yet (owners get an email and must approve it) |
| No check run, everything else works | Checks permission missing, or `check-run: false` |
| Inline comments listed under "not posted inline" in the summary | GitHub rejected the line (not part of the diff); the bot retries each comment separately and lists those that still fail |
| Very large PRs | GitHub refuses the unified diff above 20,000 lines; the bot builds the diff from the files API instead (GitHub omits patches for individual huge files) |
