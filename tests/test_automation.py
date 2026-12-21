"""Exercise retry decisions without a GitHub token or network access."""
import os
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
