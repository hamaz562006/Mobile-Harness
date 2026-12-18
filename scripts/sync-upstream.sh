#!/usr/bin/env bash
set -euo pipefail

UPSTREAM_URL="https://github.com/techjarves/Mobile-Harness.git"
UPSTREAM_BRANCH="main"
SYNC_BRANCH="sync/upstream-$(date +%Y%m%d)"

# Enable merge=ours driver for fork-owned files listed in .gitattributes
git config merge.ours.driver true

# Add upstream remote if missing
if ! git remote get-url upstream >/dev/null 2>&1; then
    git remote add upstream "$UPSTREAM_URL"
fi

echo "==> Fetching upstream ($UPSTREAM_URL)..."
git fetch upstream "$UPSTREAM_BRANCH" --tags

echo "==> Creating sync branch: $SYNC_BRANCH"
git checkout -b "$SYNC_BRANCH"

echo "==> Merging upstream/$UPSTREAM_BRANCH (no-commit so you can review conflicts cleanly)..."
set +e
git merge --no-commit --no-ff "upstream/$UPSTREAM_BRANCH"
MERGE_RC=$?
set -e

# Remove upstream languages intentionally excluded by this fork
for loc in values-ar values-es values-hi values-ru values-zh; do
    if [ -d "app/src/main/res/$loc" ]; then
        git rm -rf --ignore-unmatch "app/src/main/res/$loc" >/dev/null || rm -rf "app/src/main/res/$loc"
        echo "Removed excluded locale: $loc"
    fi
done

# Run automated fork-hook check
echo "==> Running fork hook verification..."
python3 scripts/verify-fork-hooks.py || true

if [ "$MERGE_RC" -ne 0 ]; then
    echo ""
    echo "==> Conflicts detected. Review files marked [FORK-START] / [FORK-END]:"
    git diff --name-only --diff-filter=U
    echo ""
    echo "After resolving, run:"
    echo "  python3 scripts/verify-fork-hooks.py && git commit -m 'chore: sync upstream Mobile-Harness'"
    exit 1
fi

echo ""
echo "Clean merge ready! Review with 'git diff --stat' and commit."
