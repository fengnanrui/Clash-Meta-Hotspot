#!/usr/bin/env bash
# Retry transport failures only. Never retry a failing assertion, merge or signature check.
retry_network() {
    local output rc attempt
    output=$(mktemp)
    for attempt in 1 2 3; do
        if "$@" >"$output.stdout" 2>"$output"; then
            cat "$output.stdout"
            cat "$output" >&2
            rm -f "$output" "$output.stdout"
            return 0
        else
            rc=$?
        fi
        cat "$output" >&2
        if ! grep -Eiq 'timed? out|timeout|connection (reset|refused)|could not resolve|unexpected EOF|HTTP[^0-9]*(429|50[0234])|TLS handshake|remote end hung up' "$output"; then break; fi
        if [[ $attempt -lt 3 ]]; then sleep "$((attempt * 5))"; fi
    done
    rm -f "$output" "$output.stdout"
    return "$rc"
}
