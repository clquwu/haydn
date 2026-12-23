#!/usr/bin/env bash
# Every test for two phones, in the order in which they need each other's chats and Spaces. Some start over with new accounts,
# so `mobilewright test` alone would take them away from the tests after it. First: scripts/two-phones.sh up, or reset.
# Not in here: 6-browser is skipped unless the app was built with haydn.linkedBrowser=true, 9-server-list and 9-update need
# builds of their own, 9-traffic its own server, and three-* a third phone.
set -uo pipefail
cd "$(dirname "$0")/.."
failed=0
for round in "1- 2-chat 2-attachments" 3- 6- 4- 5- 7- 9-two-hubs 8- lost-servers "9-asked 9-other 9-second 9-forwarding 9-two-relays"; do
    # shellcheck disable=SC2086
    npx mobilewright test --max-failures=0 $round || failed=1
done
exit $failed
