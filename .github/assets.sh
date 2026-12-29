#!/usr/bin/env bash
source .github/retry.sh

# Resolve mutable release names to a specific GitHub asset before downloading.
download_asset() {
    local repo=$1 tag=$2 name=$3 target=$4 row id digest attempt
    local part="$target.part"
    for attempt in 1 2; do
        row=$(retry_network gh api "repos/$repo/releases/tags/$tag" |
            jq -er --arg name "$name" '
                [.assets[] | select(.name == $name and .state == "uploaded")] |
                if length == 1 then .[0] | [.id,.digest] | @tsv
                else error("Expected exactly one uploaded asset: " + $name) end') || return 1
        read -r id digest <<< "$row"
        if [[ ! $id =~ ^[0-9]+$ || ! $digest =~ ^sha256:[0-9a-f]{64}$ ]]; then
            echo "::error::Invalid GitHub asset ID or SHA-256 for $repo/$name" >&2
            return 1
        fi
        if retry_network gh api -H 'Accept: application/octet-stream' \
                "repos/$repo/releases/assets/$id" > "$part"; then
            if ! echo "${digest#sha256:}  $part" | sha256sum -c -; then
                rm -f "$part"
                echo "::error::SHA-256 mismatch for $repo/$name (asset $id)" >&2
                return 1
            fi
            mv "$part" "$target" || return 1
            printf '%s %s %s asset=%s %s\n' "$repo" "$tag" "$name" "$id" "$digest" >> "$RUNNER_TEMP/assets.txt"
            return 0
        fi
        rm -f "$part"
        if [[ $attempt == 1 ]]; then
            echo "Rechecking $repo/$name in case the asset was replaced during download" >&2
        fi
    done
    echo "::error::Failed to download $repo/$name" >&2
    return 1
}
