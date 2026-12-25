#!/usr/bin/env bash
# Every test for two phones, in the order in which they need each other's chats and Spaces. Some start over with new accounts,
# so `mobilewright test` alone would take them away from the tests after it. First: scripts/two-phones.sh up, or reset.
# Not in here: 6-browser is skipped unless the app was built with haydn.linkedBrowser=true, 9-server-list and 9-update need
# builds of their own, 9-traffic its own server, and three-* a third phone. 7-long-chat (25 minutes), 7-gap, 9-damaged-hub,
# 9-large-space and 9-fingerprint need a start of their own: see the first lines of each.
set -uo pipefail
cd "$(dirname "$0")/.."
failed=0
for round in 0- "1- 2-" 3- 6- 4- 5- "9-two-hubs 9-three-hubs" 7-account 8-backup lost-servers \
    "1- 4-groups 7-forget" "1- 4-groups 7-handed 7-restore" 7-username "1- 7-words" "1- 8-delete" \
    "9-asked 9-other 9-second 9-forwarding 9-two-relays 9-locked 9-server-down"; do
    # shellcheck disable=SC2086
    npx mobilewright test --max-failures=0 $round || failed=1
done
exit $failed
