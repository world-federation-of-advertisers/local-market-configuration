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
TEST_DIR = Path(__file__).resolve().parent
SCRIPT = TEST_DIR.parent / "validate-event-templates.sh"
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

        self.releases_file = self.repo / "releases.json"
        fake_bin = TEST_DIR / "bin"
        self.env = {
            **os.environ,
            "PATH": f"{fake_bin}{os.pathsep}{os.environ['PATH']}",
            "RELEASE_FIXTURE": str(self.releases_file),
            "LC_ALL": "C",
        }

        # CI validates real descriptor sets separately. These tests exercise how the
        # shell script selects and verifies the baseline and propagates checker failure.
        self.checker = self.repo / "bazel-bin/src/main/kotlin/org/halo_cmm/tools/CompareEventTemplates"
        self.checker.parent.mkdir(parents=True)
        self.stub_checker("true")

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

    def stub_checker(self, command):
        self.checker.unlink(missing_ok=True)
        self.checker.symlink_to(shutil.which(command))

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

    def assert_baseline_selected(self, result):
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(f"Comparing with published baseline {BASELINE_TAG}", result.stdout)

    def test_pr_and_first_publish_select_same_latest_complete_stable_release(self):
        previous = self.release("v0.3.2", 2)
        preview = self.release("v0.4.1-rc1", 4, prerelease=True)
        incomplete = self.release("v0.4.1", 5, markets=MARKETS[:1])
        candidate = self.release(CANDIDATE_TAG, 6, markets=())
        first_page = [incomplete, preview]
        second_page = [self.baseline, previous]

        self.assert_baseline_selected(self.run_validation(first_page, second_page))
        self.assert_baseline_selected(
            self.run_validation([candidate, *first_page], second_page, release_tag=CANDIDATE_TAG),
        )

    def test_release_rerun_skips_its_own_assets_and_newer_releases(self):
        candidate = self.release(CANDIDATE_TAG, 6)
        newer = self.release("v0.6.0", 7)
        self.assert_baseline_selected(
            self.run_validation([newer, candidate, self.baseline], release_tag=CANDIDATE_TAG),
        )

    def test_pr_fails_when_a_new_stable_release_supersedes_the_pin(self):
        newer = self.release(CANDIDATE_TAG, 6)
        result = self.run_validation([newer, self.baseline])
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(f"latest eligible release is {CANDIDATE_TAG}", result.stderr)

    def test_baseline_bytes_must_match_pin_even_if_release_digest_changes(self):
        replacement = self.repo / "assets" / BASELINE_TAG / asset_name(MARKETS[0])
        replacement.write_text("replacement descriptor", encoding="utf-8")
        self.baseline["assets"][0]["digest"] = (
            "sha256:" + hashlib.sha256(replacement.read_bytes()).hexdigest()
        )

        result = self.run_validation([self.baseline])
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("computed checksum did NOT match", result.stderr)

    def test_checker_failure_fails_pr_and_release_validation(self):
        self.stub_checker("false")
        pending = self.release(CANDIDATE_TAG, 6, markets=())
        for tag in (None, CANDIDATE_TAG):
            with self.subTest(release_tag=tag):
                result = self.run_validation([pending, self.baseline], release_tag=tag)
                self.assertEqual(result.returncode, 1, result.stderr)


if __name__ == "__main__":
    unittest.main()
