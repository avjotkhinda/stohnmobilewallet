# Repository controls (findings F-10 and F-11)

Two findings from the deep audit are not about the app at all: `main` had no protection, and a
commit that reached `main` did not have to be signed. Both are settings on GitHub. **No commit can
turn either one on**, so this page is the list of changes a repository maintainer has to make by
hand, and `tools/verify-repository-controls.sh` is how we find out whether they are in place.

| Finding | What it asks for | Where it is set |
| --- | --- | --- |
| **F-10** | `main` merges only a reviewed pull request that passed CI, and cannot be forced or deleted | Settings → Branches, or Settings → Rules |
| **F-11** | Every commit on `main` carries a signature GitHub verifies | The same rule, "Require signed commits" |

## What the repository now does by itself

- `tools/verify-repository-controls.sh` reads `main`'s protection from the API and reports each
  setting that is missing, with the page that fixes it. It accepts either a classic branch
  protection rule or a ruleset, and says which one answered.
- `.github/workflows/repository-controls.yml` runs that check every Monday and on demand, so a
  setting that is switched off later shows up as a red run instead of staying invisible.
- `.github/CODEOWNERS` names the paths where a mistake costs most — the runtime pins, the app lock,
  the wallet and backup code, the release pipeline, the check scripts and the dependency pins — so
  "Require review from Code Owners" has something to act on.
- The `release` job signs the release-record commit it commits on the runner when
  `STOHN_COMMIT_SIGNING_KEY` is set, verifies the signature, pushes it to a `release-record/<version>`
  branch and opens a pull request for it, so the record arrives by the same reviewed, checked route
  as any other change. Before the build it asks `tools/verify-repository-controls.sh --record`
  whether such a commit can pass a pull request at all, and fails early with the missing setting in
  the message.

What none of that can do is change a setting. The list below is the remainder.

## Settings to change by hand

Do them in this order. Steps 1–3 are F-10, steps 4–5 are F-11, and step 6 is what keeps the release
job working once they are on.

### 1. Protect the default branch

Settings → Branches → **Add branch protection rule** (or Settings → Rules → **New ruleset** →
New branch ruleset, targeting the default branch). Both give the same result; the check accepts
either. Use a branch protection rule if you want the settings in one form that older tooling reads.

| Setting | Value |
| --- | --- |
| Branch name pattern | `main` |
| Require a pull request before merging | on |
| Required approvals | 1 or more |
| Dismiss stale pull request approvals when new commits are pushed | on |
| Require review from Code Owners | on |
| Require status checks to pass before merging | on |
| Require branches to be up to date before merging | on |
| Status checks to require | `build`, `release-smoke`, `Verification metadata is minimal and complete` |
| Require conversation resolution before merging | on |
| Do not allow force pushes | on (force pushes off) |
| Do not allow deletions | on |
| Do not allow bypassing the above settings | on (the rule binds administrators) |

The three required checks are the jobs that run on every pull request. `release`, `reproducibility`
and `reproducibility-compare` only run after a release, so requiring them would block every merge.

"Require approvals: 1" only protects anything when a second person exists: GitHub does not let the
author approve their own pull request. With one maintainer the merge still needs an approval from
someone else, so a second reviewer account is part of this finding, not an optional extra.

### 2. Require signed commits

Same rule (or same ruleset), **Require signed commits** on. This is F-11: GitHub then refuses any
commit on `main` whose signature it cannot verify — unsigned, badly signed, or signed by a key that
is not on a GitHub account.

Squash merges and rebase merges that GitHub performs are signed by GitHub itself, so requiring
signatures does not mean signing by hand for every pull request.

### 3. Turn off merge methods that rewrite history

Settings → General → Pull requests: leave **Squash merging** on, and turn **Merge commits** and
**Rebase merging** off if you want a linear history whose every commit is reviewed. Not required by
the finding, but it removes one way an unreviewed commit reaches `main`.

### 4. Register a signing key for each maintainer

Settings → SSH and GPG keys → **New SSH key**, Key type **Signing Key**, or a GPG key through
**New GPG key**. Then, once per clone:

```sh
git config user.signingkey ~/.ssh/id_ed25519.pub
git config gpg.format ssh
git config commit.gpgsign true
```

Check that a commit is verified, not merely signed:

```sh
git log --show-signature -1
git verify-commit HEAD
```

GitHub's own check is the one that counts: the commit shows a **Verified** badge on the commit page,
and `gh api repos/{owner}/{repo}/commits/{sha} --jq .commit.verification.verified` prints `true`.

### 5. Create the release-bot signing key

The `release` job commits the release record on the runner. Once signatures are required, that
commit has to be signed too, and no human is present to sign it. Make one key for it:

```sh
ssh-keygen -t ed25519 -C "stohn release record" -f stohn-release-commit-signing -N ''
```

- Add the **public** half as a Signing Key on the account that should own the automated commit.
- Save the **private** half as the repository secret `STOHN_COMMIT_SIGNING_KEY` (Settings → Secrets
  and variables → Actions → New repository secret). Paste the whole file, including the
  `-----BEGIN OPENSSH PRIVATE KEY-----` lines.
- Set the repository variables `STOHN_COMMIT_SIGNING_NAME` and `STOHN_COMMIT_SIGNING_EMAIL` to that
  account's verified name and email. GitHub checks the signature against the committer email, so
  without these the commit is signed but reads **Unverified**, and a branch that requires
  signatures refuses it.
- Keep the private half in the offline custody described in `CONTRIBUTING.md` next to the keystore.
  Losing it does not lose the app identity; it only means the record commit cannot be signed until a
  new key is registered.

### 6. Give the release job a token that opens the record pull request

The release job pushes the record commit to a `release-record/<version>` branch and opens a pull
request from it, so the record takes the same route as every other change: the three required checks,
then a review, then a merge. Keep the ruleset free of bypasses — a bypass would let the record skip
that route and make `tools/verify-repository-controls.sh` report the bypass as a finding.

One secret is recommended for that: `STOHN_RELEASE_RECORD_TOKEN`, set to a fine-grained token with
**Contents: read and write** and **Pull requests: read and write** on this repository. Without it the
record pull request is still opened, with the runner's own `GITHUB_TOKEN`, but a branch pushed with
that token starts no workflow run: `build`, `release-smoke` and `Verification metadata is minimal and
complete` will not report on their own, and the run carries a warning saying so. Close and reopen the
pull request once to start them. Nothing fails; the merge is just one step further away. For that
fallback to open a pull request at all, Settings → Actions → General → Workflow permissions must
allow GitHub Actions to create pull requests.

Until this merge happens, `scripts/verify-baseline-committed.sh` fails the next release, which is the
check working as intended. Nothing merges the pull request automatically: with "Require approvals: 1"
on, a second person has to approve it, which is the point of F-10.

### 7. Require actions to be pinned (adjacent, and worth doing at the same time)

Settings → Actions → General → **Require actions to be pinned to a full-length commit SHA**. Every
action in this repository already is (`tools/verify-action-runtimes.sh` keeps them current); the
setting makes it a rule instead of a habit. This is not part of F-10 or F-11.

## How to check the result

```sh
GH_TOKEN=$(gh auth token) ./tools/verify-repository-controls.sh
```

Pass a token: the protection endpoint refuses an anonymous caller on some repositories, and a
refusal is reported as could-not-check, not as a pass. The script prints one line per setting, `ok`
or `MISS` with the page that fixes it, and exits non-zero while anything is missing. The same check runs
in the `repository-controls` workflow every Monday, so the answer stays available after the settings
page is closed.

Two things it cannot see: whether the one approving review comes from a different person (GitHub
does not let an author approve their own pull request, so the review requirement covers it), and
whether the release job's token is still valid. It reports any bypass actor it finds as a finding,
so the release record cannot quietly skip the review it is supposed to get.
