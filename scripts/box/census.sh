#!/usr/bin/env bash
# Log census for the CT132 container since its last start: ERROR / WARN counts
# plus the top distinct messages. Run on the box via scripts/box/box.ps1.
#
# docker logs lines carry ANSI colour codes ("\e[33m WARN\e[0m"), so a plain
# `grep -c ' WARN '` counts 0 even when WARNs exist (TODO §2, 12-07) — the
# codes are stripped first. LOG_FILE=<path> censuses a saved log instead of
# docker (used by tests/test_119_box_census.py).
set -eu
CONTAINER=${CONTAINER:-simple-photos}
TMP=$(mktemp /tmp/census.XXXXXX)
trap 'rm -f "$TMP"' EXIT
if [ -n "${LOG_FILE:-}" ]; then
  SRC_CMD() { cat "$LOG_FILE"; }
else
  STARTED=$(docker inspect "$CONTAINER" --format '{{.State.StartedAt}}')
  echo "container $CONTAINER started $STARTED"
  SRC_CMD() { docker logs --since "$STARTED" "$CONTAINER" 2>&1; }
fi
SRC_CMD | sed -E 's/\x1b\[[0-9;]*m//g' > "$TMP"
echo "lines $(wc -l < "$TMP")"
echo "ERROR: $(grep -c ' ERROR ' "$TMP" || true)  WARN: $(grep -c ' WARN ' "$TMP" || true)"
grep -E ' (ERROR|WARN) ' "$TMP" \
  | sed -E 's/^[0-9TZ:.-]+ +//; s/(run_id|batch_id|blob_id|photo_id|user_id|id)=[^ ]+/\1=*/g' \
  | cut -c1-200 | sort | uniq -c | sort -rn | head -15 || true
