#!/usr/bin/env bash
set -euo pipefail
source .github/retry.sh
repo=$GITHUB_REPOSITORY
tag=$RELEASE_TAG
view() { gh release view "$tag" --repo "$repo" --json isDraft --jq .isDraft; }
if ! draft=$(retry_network view); then
    # An interrupted create may already have left a draft. Check again before uploading.
    gh release create "$tag" --draft --repo "$repo" --verify-tag \
        --title "Clash-Meta-Hotspot ${tag#v}" --generate-notes || draft=$(retry_network view)
fi
draft=$(retry_network view)
if [[ "$draft" == true ]]; then
    retry_network gh release upload "$tag" dist/* --clobber --repo "$repo"
    retry_network gh release edit "$tag" --draft=false --latest --repo "$repo"
fi
[[ "$(retry_network view)" == false ]]
retry_network gh release view "$tag" --repo "$repo" --json assets \
    --jq '.assets[] | [.digest,.name] | @tsv' > "$RUNNER_TEMP/published"
for item in dist/*; do
    hash=$(sha256sum "$item" | cut -d' ' -f1)
    grep -Fx "sha256:$hash"$'\t'"${item##*/}" "$RUNNER_TEMP/published"
done
