#!/usr/bin/env bash
# Downloads the TLA+ tools and the community modules CI uses into the current directory, checked against the pins in
# .github/workflows/formal.yml: fetch-tools.sh
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
pin() {
  local value
  value="$(sed -n "s/^  $1: '\{0,1\}\([^' ]*\)'\{0,1\}$/\1/p" "$root/.github/workflows/formal.yml")"
  [ -n "$value" ] || { echo "$0: no $1 in formal.yml" >&2; exit 1; }
  echo "$value"
}
tools_release="$(pin TLA_TOOLS_RELEASE)"
tools_sha="$(pin TLA_TOOLS_SHA256)"
modules_version="$(pin COMMUNITY_MODULES_VERSION)"
modules_sha="$(pin COMMUNITY_MODULES_SHA256)"
"$root/scripts/fetch-asset.sh" \
  "https://github.com/EtaCassiopeia/zio-openfeature/releases/download/$tools_release/tla2tools.jar" "$tools_sha" tla2tools.jar
"$root/scripts/fetch-asset.sh" \
  "https://github.com/tlaplus/CommunityModules/releases/download/$modules_version/CommunityModules-deps.jar" \
  "$modules_sha" CommunityModules-deps.jar
