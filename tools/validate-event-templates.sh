#!/usr/bin/env bash
# Copyright 2026 The Cross-Media Measurement Authors
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#      http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

set -euo pipefail
cd "$(dirname "$0")/.."

readonly downloads="https://github.com/world-federation-of-advertisers"
readonly validator_release=v0.5.53
readonly baseline_release=v0.3.2
tmp="$(mktemp -d)"
readonly tmp
trap 'rm -rf "$tmp"' EXIT

download() {
  local url="$1" file="$2" sha256="$3"
  curl --fail --silent --show-error --location --retry 3 "$url" --output "$file"
  printf '%s  %s\n' "$sha256" "$file" | shasum -a 256 -c -
}

readonly validator="$tmp/EventTemplateValidator_deploy.jar"
download "$downloads/cross-media-measurement/releases/download/$validator_release/EventTemplateValidator_deploy.jar" \
  "$validator" d3edf025ff501e4afcd0775ec994dcedfedd9a7e44a4249e1b1fe5c7445f35e2

validate_market() {
  local event_type="$1" candidate="$2" asset="$3" sha256="$4"
  shift 4
  local baseline="$tmp/$asset"
  download "$downloads/local-market-configuration/releases/download/$baseline_release/$asset" \
    "$baseline" "$sha256"
  java -jar "$validator" --event-proto="$event_type" --descriptor-set="$candidate"
  bazel-bin/src/main/kotlin/org/halo_cmm/tools/CompareEventTemplates \
    "$event_type" "$baseline" "$candidate" "$@"
}

# Aquila v4 is unused; v6 reissues its geo, parental status, and device dimensions.
validate_market halo_cmm.aquila.us.eventtemplate.v1.Event \
  bazel-bin/aquila/us/eventtemplate/v1/event_descriptor_set.pb \
  aquila_us_event_descriptor_set.pb ce03dd61afe1b9b2268e20b1f595204863b9eb756da154661ac667e138cf0b4f 4
validate_market halo_cmm.origin.uk.eventtemplate.v1.Event \
  bazel-bin/origin/uk/eventtemplate/v1/event_descriptor_set.pb \
  origin_uk_event_descriptor_set.pb 3e894f9a0e02b21d3babf080a757f249745677fa4161730c3e6854dfad54dd01
