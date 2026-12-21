#!/usr/bin/env bash
# Only resume the recorded workflow itself, never sign an arbitrary candidate branch tip.
resume_interrupted() {
    local ref=$1 run summary
    run=$(git show -s --format='%(trailers:key=Hotspot-Run,valueonly)' "$ref")
    if [[ ! "$run" =~ ^[0-9]+$ ]]; then return 0; fi
    if ! summary=$(retry_network gh api "repos/$GITHUB_REPOSITORY/actions/runs/$run" \
        --jq '[.path,.event,.head_branch,.run_attempt,.conclusion] | @tsv'); then
        echo "::warning::Unable to verify previous run $run"
        return 0
    fi
    echo "Previous attempt $run: $summary"
    local workflow event head attempt conclusion
    read -r workflow event head attempt conclusion <<< "$summary"
    [[ "$workflow" == .github/workflows/upstream.yml && "$head" == main && "$attempt" == 1 ]] || return 0
    [[ "$event" == schedule || "$event" == workflow_dispatch ]] || return 0
    case "$conclusion" in
        cancelled|timed_out|startup_failure) ;;
        failure)
            local failed
            failed=$(gh api "repos/$GITHUB_REPOSITORY/actions/runs/$run/jobs" \
                --jq '.jobs[].steps[]? | select(.conclusion=="failure") | .name') || return 0
            case "$failed" in
                'Prepare Android SDK and patched Go'|'Upload release assets'|'Run actions/checkout@'*|'Run actions/download-artifact@'*|'Run actions/upload-artifact@'*) ;;
                *) echo "Manual review required: $failed"; return 0;;
            esac ;;
        *) return 0;;
    esac
    gh run rerun "$run" --failed --repo "$GITHUB_REPOSITORY" || echo "::warning::Cannot resume run $run"
}
