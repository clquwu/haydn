#!/usr/bin/env bash
# sets.sh [NAME...]: these sets from sets.txt one after the other, or all of them. What came out is in .run/results/all.log
# A set takes 3 to 60 minutes, all of them more than a day. Stops when two sets in a row fail at their first test: then something is
# wrong with all of them. NEW=yes leaves out what already passed with the same app.
set -uo pipefail
cd "$(dirname "$0")/.."; mkdir -p .run/results; all=.run/results/all.log
[ $# -gt 0 ] || set -- $(grep -vE '^(#|$)' scripts/sets.txt | cut -d' ' -f1)
bad=0; failed=0
for name in "$@"; do
    log=".run/results/$name.log"
    if [ "${NEW:-no}" = yes ] && grep -q "^PASSED: " "$log" 2>/dev/null; then
        kind="$(sed -n 's/^APP \([a-z]*\)\.apk, .*/\1/p' "$log")"
        if grep -qF "$(cat ".run/apps/$kind.txt" 2>/dev/null || echo nothing)" "$log"; then echo "$name passed already"; continue; fi
    fi
    bash scripts/set.sh "$name"; code=$?
    [ $code != 130 ] || exit 130
    [ $code = 0 ] || failed=1
    { echo "#### $name $(date '+%Y-%m-%d %H:%M')"; grep -E "✘|passed|failed|skipped|^NOT|^APP|FAILED" "$log"; } >>"$all"
    if [ $code = 3 ] || grep -E "✓|✘" "$log" | head -1 | grep -q "✘"; then bad=$((bad + 1)); else bad=0; fi
    [ $bad -lt 2 ] || { echo "Two sets in a row failed at once, so it stops here. Look at $log" | tee -a "$all"; exit 1; }
done
exit $failed
