#!/usr/bin/env bash
set -euo pipefail

# Rewrites every commit's author and committer identity in local git history to the owner's
# GitHub noreply address before flipping the repository to Public.
#
# Review carefully and run manually when ready; do not run on shared branches without coordinating.

REPO_ROOT="$(git rev-parse --show-toplevel)"
cd "$REPO_ROOT"

NOREPLY_NAME="${RELAY_NOREPLY_NAME:-Nilesh Sankhla}"
NOREPLY_EMAIL="${RELAY_NOREPLY_EMAIL:-225133032+NileshSankhla@users.noreply.github.com}"

if [ -n "$(git status --porcelain)" ]; then
  echo "Error: working tree is not clean. Commit or stash changes first." >&2
  exit 1
fi

export NOREPLY_NAME NOREPLY_EMAIL
export FILTER_BRANCH_SQUELCH_WARNING=1

if command -v git-filter-repo >/dev/null 2>&1; then
  git filter-repo --force --commit-callback "
    commit.author_name = b\"${NOREPLY_NAME}\"
    commit.author_email = b\"${NOREPLY_EMAIL}\"
    commit.committer_name = b\"${NOREPLY_NAME}\"
    commit.committer_email = b\"${NOREPLY_EMAIL}\"
  "
else
  git filter-branch -f --env-filter '
    export GIT_AUTHOR_NAME="$NOREPLY_NAME"
    export GIT_AUTHOR_EMAIL="$NOREPLY_EMAIL"
    export GIT_COMMITTER_NAME="$NOREPLY_NAME"
    export GIT_COMMITTER_EMAIL="$NOREPLY_EMAIL"
  ' --tag-name-filter cat -- --all
  rm -rf .git/refs/original/
fi

echo "Rewrote all commit author/committer identities to: $NOREPLY_NAME <$NOREPLY_EMAIL>"
git log --format="%h %an <%ae> | %cn <%ce> %s"
echo ""
echo "Next manual steps before flipping repository visibility to Public:"
echo "  1. Verify secrets/PII scan: gitleaks git --redact=100 --log-opts='--all' --no-banner"
echo "  2. Force-push rewritten branch & tags:"
echo "       git push --force-with-lease origin main"
echo "       git push --force --tags origin"
