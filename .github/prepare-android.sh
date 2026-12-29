#!/usr/bin/env bash
set -euo pipefail
source .github/assets.sh
trap 'echo "::error::Android preparation failed at line $LINENO"' ERR
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" 'platforms;android-35' 'build-tools;35.0.0' 'ndk;29.0.14206865' 'cmake;3.22.1'
mkdir -p "$RUNNER_TEMP/cmfa-go"
: > "$RUNNER_TEMP/assets.txt"
download_asset MetaCubeX/go build go1.26.linux-amd64.tar.gz "$RUNNER_TEMP/cmfa-go.tar.gz"
tar -xzf "$RUNNER_TEMP/cmfa-go.tar.gz" -C "$RUNNER_TEMP/cmfa-go"
head -n 1 "$RUNNER_TEMP/cmfa-go/go/VERSION" | grep -Ex 'go1\.26(\.[0-9]+)?' >> "$RUNNER_TEMP/assets.txt"
for change in .github/patch/*.patch; do
  patch -d "$RUNNER_TEMP/cmfa-go/go" -p1 < "$change"
done
echo "$RUNNER_TEMP/cmfa-go/go/bin" >> "$GITHUB_PATH"
cp /etc/ssl/certs/ca-certificates.crt core/src/foss/golang/clash/component/ca/ca-certificates.crt
printf 'sdk.dir=%s\ncustom.application.id=com.github.metacubex.clash.hotspot\nremove.suffix=true\n' "$ANDROID_HOME" > local.properties

bash .github/inputs.sh
