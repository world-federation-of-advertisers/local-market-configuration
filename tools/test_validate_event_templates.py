# Copyright 2026 The Cross-Media Measurement Authors
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

"""Tests release selection and verification in validate-event-templates.sh."""

import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


MARKETS = (
    ("aquila", "us"),
    ("origin", "uk"),
)
SCRIPT = Path(__file__).with_name("validate-event-templates.sh")
BASELINE_TAG = "v0.4.0"
CANDIDATE_TAG = "v0.5.0"


def asset_name(market):
    return "_".join(market) + "_event_descriptor_set.pb"


class ValidateEventTemplatesTest(unittest.TestCase):
    def setUp(self):
        temp_dir = tempfile.TemporaryDirectory()
        self.addCleanup(temp_dir.cleanup)
        self.repo = Path(temp_dir.name)
        (self.repo / "tools").mkdir()
        self.script = self.repo / "tools" / SCRIPT.name
        shutil.copyfile(SCRIPT, self.script)

        fake_bin = self.repo / "fake-bin"
        fake_bin.mkdir()
        self.write_executable(fake_bin / "gh", 'cat "$RELEASE_FIXTURE"\n')
        self.releases_file = self.repo / "releases.json"
        self.comparisons = self.repo / "comparisons.tsv"
        self.env = {
            **os.environ,
            "PATH": f"{fake_bin}{os.pathsep}{os.environ['PATH']}",
            "RELEASE_FIXTURE": str(self.releases_file),
            "COMPARISONS": str(self.comparisons),
        }

        bazel_bin = self.repo / "bazel-bin"
        checker = bazel_bin / "src/main/kotlin/org/halo_cmm/tools/CompareEventTemplates"
        checker.parent.mkdir(parents=True)
        # The actual checker has Kotlin tests; here record the files the driver passes it.
        self.write_executable(
            checker,
            '''printf '%s\\t%s\\t%s\\n' "$1" "$(cat "$2")" "$(cat "$3")" >> "$COMPARISONS"
if [[ $(cat "$3") == incompatible ]]; then
  printf '%s\\n' 'incompatible event descriptor' >&2
  exit 1
fi
''',
        )
        self.candidates = {}
        for market, country in MARKETS:
            candidate = bazel_bin / market / country / "eventtemplate/v1/event_descriptor_set.pb"
            candidate.parent.mkdir(parents=True)
            candidate.write_text(f"candidate {market}", encoding="utf-8")
            self.candidates[(market, country)] = candidate

        self.baseline = self.release(BASELINE_TAG, 3)
        lock = self.repo / "tools/event-template-baseline.json"
        lock.write_text(
            json.dumps(
                {
                    "tag": BASELINE_TAG,
                    "sha256": {
                        asset["name"]: asset["digest"].removeprefix("sha256:")
                        for asset in self.baseline["assets"]
                    },
                },
            ),
            encoding="utf-8",
        )

    @staticmethod
    def write_executable(path, text):
        path.write_text("#!/usr/bin/env bash\nset -euo pipefail\n" + text, encoding="utf-8")
        path.chmod(0o755)

    def release(self, tag, day, prerelease=False, markets=MARKETS):
        assets = []
        for market in markets:
            name = asset_name(market)
            path = self.repo / "assets" / tag / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(f"{tag} {market[0]}", encoding="utf-8")
            assets.append(
                {
                    "name": name,
                    "state": "uploaded",
                    "browser_download_url": path.as_uri(),
                    "digest": "sha256:" + hashlib.sha256(path.read_bytes()).hexdigest(),
                },
            )
        return {
            "id": day,
            "tag_name": tag,
            "published_at": f"2026-01-{day:02}T00:00:00Z",
            "draft": False,
            "prerelease": prerelease,
            "assets": assets,
        }

    def run_validation(self, *pages, release_tag=None):
        self.releases_file.write_text(json.dumps(pages), encoding="utf-8")
        self.comparisons.unlink(missing_ok=True)
        command = ["bash", str(self.script)]
        if release_tag:
            command.append(release_tag)
        return subprocess.run(
            command,
            env=self.env,
            capture_output=True,
            text=True,
            timeout=10,
        )

    def assert_baseline_compared(self, result):
        self.assertEqual(result.returncode, 0, result.stderr)
        actual = self.comparisons.read_text(encoding="utf-8").splitlines()
        self.assertEqual(
            actual,
            [
                f"halo_cmm.{market}.{country}.eventtemplate.v1.Event\t"
                f"{BASELINE_TAG} {market}\tcandidate {market}"
                for market, country in MARKETS
            ],
        )

    def test_pr_and_first_publish_select_same_latest_complete_stable_release(self):
        previous = self.release("v0.3.2", 2)
        preview = self.release("v0.4.1-rc1", 4, prerelease=True)
        incomplete = self.release("v0.4.1", 5, markets=MARKETS[:1])
        candidate = self.release(CANDIDATE_TAG, 6, markets=())
        first_page = [incomplete, preview]
        second_page = [self.baseline, previous]

        self.assert_baseline_compared(self.run_validation(first_page, second_page))
        self.assert_baseline_compared(
            self.run_validation([candidate, *first_page], second_page, release_tag=CANDIDATE_TAG),
        )

    def test_release_rerun_skips_its_own_assets_and_newer_releases(self):
        candidate = self.release(CANDIDATE_TAG, 6)
        newer = self.release("v0.6.0", 7)
        self.assert_baseline_compared(
            self.run_validation([newer, candidate, self.baseline], release_tag=CANDIDATE_TAG),
        )

    def test_pr_fails_when_a_new_stable_release_supersedes_the_pin(self):
        newer = self.release(CANDIDATE_TAG, 6)
        result = self.run_validation([newer, self.baseline])
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(f"latest eligible release is {CANDIDATE_TAG}", result.stderr)
        self.assertFalse(self.comparisons.exists())

    def test_baseline_bytes_must_match_pin_even_if_release_digest_changes(self):
        replacement = self.repo / "assets" / BASELINE_TAG / asset_name(MARKETS[0])
        replacement.write_text("replacement descriptor", encoding="utf-8")
        self.baseline["assets"][0]["digest"] = (
            "sha256:" + hashlib.sha256(replacement.read_bytes()).hexdigest()
        )

        result = self.run_validation([self.baseline])
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(self.comparisons.exists())

    def test_incompatible_descriptor_fails_pr_and_release_validation(self):
        self.candidates[MARKETS[1]].write_text("incompatible", encoding="utf-8")
        pending = self.release(CANDIDATE_TAG, 6, markets=())
        for tag in (None, CANDIDATE_TAG):
            with self.subTest(release_tag=tag):
                result = self.run_validation([pending, self.baseline], release_tag=tag)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("incompatible event descriptor", result.stderr)


if __name__ == "__main__":
    unittest.main()
