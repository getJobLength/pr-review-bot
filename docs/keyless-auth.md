# Keyless auth for the GitHub Actions workflow

Instead of storing an `ANTHROPIC_API_KEY` secret, the workflow can sign in to the Claude API with
**workload identity federation (WIF)**. Each run asks GitHub for a short-lived OIDC token, and the Anthropic SDK
exchanges it for an access token that lasts minutes. There is no long-lived key to leak, rotate or let expire.

The API key keeps working: the workflow uses keyless auth when the repository variables below are set, and the
`ANTHROPIC_API_KEY` secret otherwise.

## 1. Create the federation in the Claude Console

You need the admin role in the Console organization.

1. Copy your **organization ID** from **Settings → Organization**
   (<https://platform.claude.com/settings/organization>).
2. Open **API keys → Workload identity** (<https://platform.claude.com/keys/workload-identity>) and click
   **Connect workload**. Pick the **GitHub Actions** tile. The wizard creates three things in one go:
   - **Issuer**: `https://token.actions.githubusercontent.com` (JWKS by discovery).
   - **Service account**: the identity the bot acts as. Its usage and spend show up under this account.
   - **Federation rule**: which GitHub tokens are accepted. Use:
     - **Subject prefix**: `repo:<owner>/<repo>:` (for this repository `repo:getJobLength/pr-review-bot:`).
       Don't use `repo:<owner>/*` on its own; that also matches runs from forks.
     - **Audience**: `https://api.anthropic.com`
     - **Claims** (recommended): `repository_owner` = `<owner>`.
     - **Workspace**: the workspace whose limits and billing apply.
     - **Scope**: `workspace:inference` is enough for the bot (Messages API only).
     - **Token lifetime**: 600 seconds is fine.
3. Note the **federation rule ID** (`fdrl_...`). If you want to pin it, also note the **service account ID**
   (`svac_...`). If the rule covers more than one workspace, note the **workspace ID** (`wrkspc_...`) as well.

### Which subject to allow

GitHub puts the trigger in the token's `sub` claim:

| Run | `sub` |
| --- | --- |
| `pull_request` | `repo:<owner>/<repo>:pull_request` |
| `issue_comment`, `pull_request_review_comment` (these run from the default branch) | `repo:<owner>/<repo>:ref:refs/heads/main` |

The bot needs both, so allow the prefix `repo:<owner>/<repo>:`. The workflow already skips pull requests from forks
and comments from people without write access, but the rule is the real boundary. Keep `repository_owner` in the
claims.

## 2. Configure the repository

In GitHub, open **Settings → Secrets and variables → Actions → Variables** and add these **repository variables**.
They are identifiers, not secrets.

| Variable | Value | Required |
| --- | --- | --- |
| `ANTHROPIC_FEDERATION_RULE_ID` | `fdrl_...` | yes |
| `ANTHROPIC_ORGANIZATION_ID` | organization UUID | yes |
| `ANTHROPIC_SERVICE_ACCOUNT_ID` | `svac_...` | no |
| `ANTHROPIC_WORKSPACE_ID` | `wrkspc_...` | only if the rule covers several workspaces |

You can then delete the `ANTHROPIC_API_KEY` secret.

## 3. What the workflow does

- `permissions: id-token: write` lets the job request a GitHub OIDC token.
- Before the review, the Review step writes a token for audience `https://api.anthropic.com` to
  `$RUNNER_TEMP/anthropic-oidc-token` and exports:
  - `ANTHROPIC_IDENTITY_TOKEN_FILE` (pointing to that file);
  - the federation variables;
  - no `ANTHROPIC_API_KEY`, because a key would take precedence over federation.
- GitHub's tokens expire after about 5 minutes and each can be exchanged only once. The SDK rereads the file at every
  exchange, so a background loop fetches a fresh token every minute while the review runs.
- The bot builds its Anthropic client with the SDK's `fromEnv()` when no API key is configured. Outside Actions the
  same works with `ANTHROPIC_PROFILE` (a profile created with `ant auth login` or a WIF profile).

## 4. Test it

The wizard watches for a successful exchange for 15 minutes. Within that window, push to a pull request or comment
`@reviewbot review`. If it fails, the rule's **authentication history** in the Console shows the reason. For example,
`match_subject_prefix` means the subject didn't match.

If the exchange is refused (for example the rule was deleted), the bot posts nothing and sets the check to neutral
with "AI review skipped: API key invalid or out of credit".

References: <https://platform.claude.com/docs/en/manage-claude/workload-identity-federation>,
<https://platform.claude.com/docs/en/manage-claude/wif-providers/github-actions>,
<https://platform.claude.com/docs/en/manage-claude/wif-reference>.
