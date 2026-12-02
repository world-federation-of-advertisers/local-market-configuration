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
readonly release_tag="${1:-}"
readonly baseline_lock=tools/event-template-baseline.json
readonly aquila_asset=aquila_us_event_descriptor_set.pb
readonly origin_asset=origin_uk_event_descriptor_set.pb
tmp="$(mktemp -d)"
readonly tmp
trap 'rm -rf "$tmp"' EXIT

download() {
  local url="$1" file="$2" sha256="$3"
  curl --fail --silent --show-error --location --retry 3 "$url" --output "$file"
  printf '%s  %s\n' "$sha256" "$file" | shasum -a 256 -c -
}

# At release time, select a baseline older than the release receiving these assets.
# In particular, a rerun must not compare an artifact with itself.
baseline="$(
  gh api --paginate --slurp 'repos/world-federation-of-advertisers/local-market-configuration/releases?per_page=100' |
    jq -ce --arg tag "$release_tag" --arg aquila "$aquila_asset" --arg origin "$origin_asset" '
      (add // []) as $releases |
      (if $tag == "" then null else
        (first($releases[] | select(.tag_name == $tag and .published_at != null))
          // error("Could not find the published candidate release: " + $tag))
      end) as $candidate |
      [ $releases[] |
        select(.published_at != null and (.draft or .prerelease | not)) |
        select($candidate == null or [.published_at, .id] < [$candidate.published_at, $candidate.id]) |
        select(any(.assets[]; .name == $aquila and .state == "uploaded")) |
        select(any(.assets[]; .name == $origin and .state == "uploaded"))
      ] | max_by([.published_at, .id]) // error("No prior stable release contains both descriptors")
    '
)"
readonly baseline
baseline_tag="$(jq -er '.tag_name' <<< "$baseline")"
pinned_tag="$(jq -er '.tag | strings | select(length > 0)' "$baseline_lock")"
if [[ "$pinned_tag" != "$baseline_tag" ]]; then
  printf 'Event template baseline is pinned to %s, but the latest eligible release is %s. Update %s with its tag and descriptor checksums.\n' \
    "$pinned_tag" "$baseline_tag" "$baseline_lock" >&2
  exit 1
fi
printf 'Comparing with published baseline %s\n' "$baseline_tag"

readonly validator="$tmp/EventTemplateValidator_deploy.jar"
download "$downloads/cross-media-measurement/releases/download/$validator_release/EventTemplateValidator_deploy.jar" \
  "$validator" d3edf025ff501e4afcd0775ec994dcedfedd9a7e44a4249e1b1fe5c7445f35e2

validate_market() {
  local event_type="$1" candidate="$2" asset="$3"
  local url sha256
  url="$(jq -er --arg asset "$asset" '
    .assets[] | select(.name == $asset and .state == "uploaded") | .browser_download_url
  ' <<< "$baseline")"
  sha256="$(jq -er --arg asset "$asset" '
    .sha256[$asset] |
    if type == "string" and test("^[0-9a-f]{64}$") then
      .
    else
      error("Missing or invalid pinned SHA-256 digest for " + $asset)
    end
  ' "$baseline_lock")"
  download "$url" "$tmp/$asset" "$sha256"
  java -jar "$validator" --event-proto="$event_type" --descriptor-set="$candidate"
  bazel-bin/src/main/kotlin/org/halo_cmm/tools/CompareEventTemplates \
    "$event_type" "$tmp/$asset" "$candidate"
}

validate_market halo_cmm.aquila.us.eventtemplate.v1.Event \
  bazel-bin/aquila/us/eventtemplate/v1/event_descriptor_set.pb \
  "$aquila_asset"
validate_market halo_cmm.origin.uk.eventtemplate.v1.Event \
  bazel-bin/origin/uk/eventtemplate/v1/event_descriptor_set.pb \
  "$origin_asset"
