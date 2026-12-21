#!/usr/bin/env bash
set -euo pipefail
upstream=$1
base=$(git merge-base HEAD "$upstream")
git merge --no-ff --no-commit "$upstream" || git rev-parse --verify MERGE_HEAD >/dev/null
# Keep the fork's automation and never run a newly merged release script.
git restore --source=HEAD --staged --worktree -- .github/workflows
git diff --cached --quiet HEAD -- .github tests app/src/test service/src/test || exit 1
conflicts=$(git diff --name-only --diff-filter=U)
[[ -z "$conflicts" || "$conflicts" == build.gradle.kts ]] || { echo "$conflicts"; exit 1; }
# Re-merge only the version file with upstream version changes removed.
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
git show HEAD:build.gradle.kts > "$scratch/ours"
git show "$base:build.gradle.kts" > "$scratch/base"
git show "$upstream:build.gradle.kts" > "$scratch/theirs"
python3 - "$scratch" <<'PY'
from pathlib import Path
import re, sys
root = Path(sys.argv[1])
base = (root / 'base').read_text()
theirs = (root / 'theirs').read_text()
for field in ('versionName', 'versionCode'):
    pattern = rf'(?m)^ *{field} = .+$'
    original, = re.findall(pattern, base)
    theirs, count = re.subn(pattern, lambda _: original, theirs)
    if count != 1:
        sys.exit('Review upstream version format')
(root / 'theirs').write_text(theirs)
PY
git merge-file "$scratch/ours" "$scratch/base" "$scratch/theirs"
cp "$scratch/ours" build.gradle.kts
git add build.gradle.kts
git diff --cached --quiet HEAD -- .github/workflows || { echo 'Review workflow changes manually'; exit 1; }
git commit --no-edit
