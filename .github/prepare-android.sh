#!/usr/bin/env bash
set -euo pipefail
source .github/retry.sh
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" 'platforms;android-35' 'build-tools;35.0.0' 'ndk;29.0.14206865' 'cmake;3.22.1'
mkdir -p "$RUNNER_TEMP/cmfa-go"
asset=$(retry_network gh api repos/MetaCubeX/go/releases/tags/build --jq '.assets[] | select(.name=="go1.26.linux-amd64.tar.gz") | [.browser_download_url, .digest] | @tsv')
read -r url digest <<< "$asset"
[[ "$digest" == sha256:394bf1891f09aeae357f53a6bd171f989e8561029a8f48f2337565027950c86b ]]
curl -fsSL --retry 3 "$url" -o "$RUNNER_TEMP/cmfa-go.tar.gz"
echo "${digest#sha256:}  $RUNNER_TEMP/cmfa-go.tar.gz" | sha256sum -c -
tar -xzf "$RUNNER_TEMP/cmfa-go.tar.gz" -C "$RUNNER_TEMP/cmfa-go"
for change in .github/patch/*.patch; do
  patch -d "$RUNNER_TEMP/cmfa-go/go" -p1 < "$change"
done
echo "$RUNNER_TEMP/cmfa-go/go/bin" >> "$GITHUB_PATH"
cp /etc/ssl/certs/ca-certificates.crt core/src/foss/golang/clash/component/ca/ca-certificates.crt
printf 'sdk.dir=%s\ncustom.application.id=com.github.metacubex.clash.hotspot\nremove.suffix=true\n' "$ANDROID_HOME" > local.properties

bash .github/inputs.sh
