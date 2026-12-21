#!/usr/bin/env bash
set -euo pipefail
source .github/retry.sh
assets=app/src/main/assets
mkdir -p "$assets"
metadata="$RUNNER_TEMP/geo.json"
retry_network gh api repos/MetaCubeX/meta-rules-dat/releases/tags/latest > "$metadata"
for remote in geoip.metadb geosite.dat GeoLite2-ASN.mmdb BundleMRS.7z; do
    target=$remote
    if [[ $remote == GeoLite2-ASN.mmdb ]]; then target=ASN.mmdb; fi
    row=$(jq -er --arg file "$remote" '.assets[] | select(.name==$file) | [.browser_download_url,.digest] | @tsv' "$metadata")
    read -r url digest <<< "$row"
    [[ "$digest" =~ ^sha256:[0-9a-f]{64}$ ]]
    curl --retry 3 -fsSL "$url" -o "$assets/$target"
    echo "${digest#sha256:}  $assets/$target" | sha256sum -c -
done
{
    echo "source $(git rev-parse HEAD)"
    echo "mihomo $(git -C core/src/foss/golang/clash rev-parse HEAD)"
    echo "Gradle 8.11.1"
    java -version 2>&1
    cat "$ANDROID_HOME"/{build-tools/35.0.0,ndk/29.0.14206865,cmake/3.22.1}/source.properties
    sha256sum .github/patch/*.patch core/src/foss/golang/clash/component/ca/ca-certificates.crt \
        "$assets"/{geoip.metadb,geosite.dat,ASN.mmdb,BundleMRS.7z} \
        "$ANDROID_HOME"/build-tools/35.0.0/{aapt,apksigner,lib/apksigner.jar}
    (cd "$RUNNER_TEMP" && sha256sum cmfa-go.tar.gz)
} > "$RUNNER_TEMP/build-inputs.txt"
