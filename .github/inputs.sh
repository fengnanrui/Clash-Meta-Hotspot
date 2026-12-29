#!/usr/bin/env bash
set -euo pipefail
source .github/assets.sh
assets=app/src/main/assets
mkdir -p "$assets"
for remote in geoip.metadb geosite.dat GeoLite2-ASN.mmdb BundleMRS.7z; do
    target=$remote
    if [[ $remote == GeoLite2-ASN.mmdb ]]; then target=ASN.mmdb; fi
    download_asset MetaCubeX/meta-rules-dat latest "$remote" "$assets/$target"
done
{
    echo "source $(git rev-parse HEAD)"
    echo "mihomo $(git -C core/src/foss/golang/clash rev-parse HEAD)"
    cat "$RUNNER_TEMP/assets.txt"
    echo "Gradle 8.11.1"
    java -version 2>&1
    cat "$ANDROID_HOME"/{build-tools/35.0.0,ndk/29.0.14206865,cmake/3.22.1}/source.properties
    sha256sum .github/patch/*.patch core/src/foss/golang/clash/component/ca/ca-certificates.crt \
        "$assets"/{geoip.metadb,geosite.dat,ASN.mmdb,BundleMRS.7z} \
        "$ANDROID_HOME"/build-tools/35.0.0/{aapt,apksigner,lib/apksigner.jar}
    (cd "$RUNNER_TEMP" && sha256sum cmfa-go.tar.gz)
} > "$RUNNER_TEMP/build-inputs.txt"
