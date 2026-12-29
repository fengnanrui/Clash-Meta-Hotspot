"""Exercise retry decisions without a GitHub token or network access."""
import hashlib
import json
import os
import tempfile
from pathlib import Path
import subprocess
import unittest

ROOT = Path(__file__).resolve().parents[1]


class RetryTest(unittest.TestCase):
    def run_script(self, body, **env):
        result = subprocess.run(["bash", "-euc", body], cwd=ROOT, text=True, capture_output=True,
                                env=dict(os.environ, GITHUB_REPOSITORY="test/project", **env))
        self.assertEqual(result.returncode, 0, result.stderr)
        return result.stdout

    def test_only_transient_errors_retry(self):
        script = """
            source .github/retry.sh
            sleep() { :; }
            count=0
            request() { count=$((count+1)); echo "$CAUSE" >&2; return 1; }
            retry_network request || true
            echo "$count"
        """
        self.assertEqual(self.run_script(script, CAUSE="Connection reset").strip(), "3")
        self.assertEqual(self.run_script(script, CAUSE="Assertion failed").strip(), "1")

    def test_automated_resume_is_bounded_and_does_not_retry_test_failures(self):
        script = r"""
            source .github/retry.sh
            source .github/resume.sh
            git() { echo 123; }
            gh() {
                case "$*" in
                    *'/jobs '*) echo "$STEP";;
                    'api '*) printf '.github/workflows/upstream.yml\tschedule\tmain\t%s\t%s\n' "$ATTEMPT" "$RESULT";;
                    *) echo "$*";;
                esac
            }
            resume_interrupted candidate
        """
        def resumed(result, step="", attempt=1):
            out = self.run_script(script, STEP=step, RESULT=result, ATTEMPT=str(attempt))
            return "run rerun 123 --failed" in out
        self.assertTrue(resumed("cancelled"))
        self.assertTrue(resumed("failure", "Upload release assets"))
        self.assertFalse(resumed("failure", "Test and build without release credentials"))
        self.assertFalse(resumed("cancelled", attempt=2))
        self.assertFalse(resumed("success"))

    def test_candidate_is_deduplicated_until_main_changes(self):
        script = r"""
            gh() { echo v99.0.0; }
            git() {
                case "$1" in
                    rev-parse) echo "$BASE";;
                    show-ref) [[ "$*" == *"codex/upstream-v99.0.0-111111111111" ]];;
                    fetch) echo "fresh attempt" >&2; return 1;;
                    *) exit 1;;
                esac
            }
            export GITHUB_STEP_SUMMARY=/dev/null RELEASE_MAIN=false
            source .github/stage-patch.sh
        """
        self.assertIn("already attempted", self.run_script(script, BASE="1"*40))
        self.assertIn("Upstream fetch unavailable", self.run_script(script, BASE="2"*40))


class AssetTest(unittest.TestCase):
    def fetch(self, payload=b"new", digest=None, replace=False):
        asset = {"name": "go.tar.gz", "state": "uploaded", "id": 42,
                 "digest": digest if digest is not None else "sha256:" + hashlib.sha256(b"new").hexdigest()}
        script = r"""
            set -o pipefail
            source .github/assets.sh
            gh() {
                case "$*" in
                    'api repos/MetaCubeX/go/releases/tags/build')
                        if [[ "$REPLACE" == 1 && ! -f "$RUNNER_TEMP/removed" ]]; then
                            echo "$META" | jq '.assets[0].id = 41'
                        else
                            echo "$META"
                        fi;;
                    *'/releases/assets/41') touch "$RUNNER_TEMP/removed"; return 1;;
                    *'/releases/assets/42') printf %s "$PAYLOAD";;
                    *) return 1;;
                esac
            }
            download_asset MetaCubeX/go build go.tar.gz "$RUNNER_TEMP/archive"
        """
        with tempfile.TemporaryDirectory() as tmp:
            archive = Path(tmp) / "archive"
            archive.write_bytes(b"old")
            result = subprocess.run(["bash", "-euc", script], cwd=ROOT, text=True, capture_output=True,
                                    env=dict(os.environ, RUNNER_TEMP=tmp, META=json.dumps({"assets": [asset]}),
                                             PAYLOAD=payload.decode(), REPLACE=str(int(replace))))
            self.assertFalse((Path(tmp) / "archive.part").exists())
            return result.returncode, archive.read_bytes()

    def test_new_digest_and_replacement_during_download(self):
        self.assertEqual(self.fetch(), (0, b"new"))
        self.assertEqual(self.fetch(replace=True), (0, b"new"))

    def test_missing_digest_and_corrupt_bytes_are_rejected(self):
        for options in ({"digest": ""}, {"payload": b"corrupt"}):
            code, content = self.fetch(**options)
            self.assertNotEqual(code, 0)
            self.assertEqual(content, b"old")
