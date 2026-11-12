#!/usr/bin/env bash
# Guards against tests collecting Notifications.TOPIC events in a plain list.
# In unit-test mode the subscriber runs on whichever thread posts the notification,
# so a plain ArrayList is written from one thread and read from the EDT (a race that
# dropped notifications and made tests time out, PLAN.md M26 problem A).
# Under plugin/src/test/kotlin, flags:
#   - mutableListOf<Notification>, ArrayList<Notification>, arrayListOf<Notification>,
#     LinkedList<Notification> (also java.util.-qualified)
#   - the type on the left side, on one line:
#     `MutableList<Notification> = mutableListOf(...) | ArrayList() | arrayListOf() | LinkedList()`
# CopyOnWriteArrayList on either side is allowed.
#
# Usage: dev/check-notification-lists.sh
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# RTLUME_NOTIFICATION_SCAN_DIR overrides the scanned directory (used by the self-test).
SCAN_DIR="${RTLUME_NOTIFICATION_SCAN_DIR:-$REPO_ROOT/plugin/src/test/kotlin}"

# (^|[^A-Za-z]) keeps CopyOnWriteArrayList<Notification> from matching ArrayList<Notification>.
PATTERN='(^|[^A-Za-z])(mutableListOf|ArrayList|arrayListOf|LinkedList)<Notification>|MutableList<Notification>[^=]*=[[:space:]]*(mutableListOf|ArrayList|arrayListOf|LinkedList)\('

if [ ! -d "$SCAN_DIR" ]; then
    echo "error: scan directory $SCAN_DIR does not exist" >&2
    exit 1
fi

# grep exits 1 on no match; that is the good case, so only 2+ is an error.
rc=0
hits="$(grep -rnE --include='*.kt' "$PATTERN" "$SCAN_DIR")" || rc=$?
if [ "$rc" -gt 1 ]; then
    echo "error: grep failed (exit $rc) scanning $SCAN_DIR" >&2
    exit 1
fi
if [ -n "$hits" ]; then
    echo "$hits"
    echo "error: Notifications.TOPIC 訂閱者在發通知的執行緒上執行（unit-test 模式），用 CopyOnWriteArrayList（PLAN.md M26 問題 A）" >&2
    exit 1
fi
echo "OK: no plain-list Notification collectors in $SCAN_DIR"
