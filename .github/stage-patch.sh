#!/usr/bin/env bash
set -euo pipefail

source .github/retry.sh
source .github/resume.sh
base=$(git rev-parse HEAD)
trap 'echo "::error::Stage failed at line $LINENO"' ERR
if [[ "$RELEASE_MAIN" == true ]]; then
    # Explicit dispatch for a fix already merged by a maintainer.
    source="main at ${base:0:12}"
    branch="codex/patch-${base:0:12}"
else
    repo=MetaCubeX/ClashMetaForAndroid
    if ! stable=$(retry_network gh api "repos/$repo/releases/latest" --jq .tag_name); then
        echo "::warning::Upstream unavailable. Check again tomorrow."
        exit 0
    fi
    [[ "$stable" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "::warning::Unexpected upstream tag"; exit 0; }
    source="ClashMetaForAndroid $stable"
    echo "Upstream $stable checked at $(date -u)" >> "$GITHUB_STEP_SUMMARY"
    previous=$(cat .github/upstream-version)
    if [[ "$(printf '%s\n' "$stable" "$previous" | sort -V | tail -1)" == "$previous" ]]; then
        echo "$stable already covered by $previous in main"
        # A failed upload may follow the atomic push of main and tag.
        if git tag --points-at HEAD | grep -Eq '^v[0-9]+\.[0-9]+\.[0-9]+$'; then
            resume_interrupted HEAD
        fi
        exit 0
    fi
    # A repaired main gets a new candidate without rewriting the failed branch.
    branch="codex/upstream-$stable-${base:0:12}"
    ref="refs/remotes/origin/$branch"
    if git show-ref --verify --quiet "$ref"; then
        echo "$stable already attempted from $base"
        if [[ "$(git rev-parse "$ref")" != "$base" ]]; then
            resume_interrupted "$ref"
        fi
        exit 0
    fi
    if ! retry_network git fetch --no-tags --no-recurse-submodules "https://github.com/$repo.git" "refs/tags/$stable"; then
        echo "::warning::Upstream fetch unavailable. Check again tomorrow."
        exit 0
    fi
    upstream=$(git rev-parse 'FETCH_HEAD^{commit}')
fi

if ! latest=$(retry_network gh api "repos/$GITHUB_REPOSITORY/releases/latest" --jq .tag_name); then
    [[ "$RELEASE_MAIN" != true ]] || exit 1
    echo "::warning::Release API unavailable. Check again tomorrow."
    exit 0
fi
[[ "$latest" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]]
if [[ "$RELEASE_MAIN" == true ]] && git diff --quiet "refs/tags/$latest" HEAD -- app service core common design hideapi build.gradle.kts; then
    echo "No new application changes since $latest"
    exit 0
fi

gh auth setup-git
git config user.name 'github-actions[bot]'
git config user.email '41898282+github-actions[bot]@users.noreply.github.com'
# A reservation survives merge conflicts, test failures and failed uploads.
retry_network git push origin "HEAD:refs/heads/$branch"
git merge-base --is-ancestor "refs/tags/$latest" HEAD
if [[ "$RELEASE_MAIN" != true ]]; then
    if ! git merge-base --is-ancestor "$upstream" HEAD; then
        bash .github/merge-upstream.sh "$upstream"
    fi
    echo "$stable" > .github/upstream-version
    git add .github/upstream-version
fi
tag=$(python3 .github/next-patch.py "$latest")
if git show-ref --verify --quiet "refs/tags/$tag"; then
    echo "::error::$tag is already reserved. Check the existing release."
    exit 1
fi
git add build.gradle.kts README.md
git commit -m "Prepare $tag from $source" -m "Hotspot-Run: $GITHUB_RUN_ID"
retry_network git push origin "HEAD:refs/heads/$branch"
printf 'base=%s\nrevision=%s\ntag=%s\n' "$base" "$(git rev-parse HEAD)" "$tag" >> "$GITHUB_OUTPUT"
