#!/usr/bin/env bash
# =====================================================================
# LigtasTubig Web - log-auditor (runs every minute from cron)
#  1. Snapshots /shared/water_events.csv into /shared/archives/
#  2. Locks each snapshot read-only with chmod 440
#  3. Trims the active CSV to the header + latest 200 rows
#  4. Keeps only the newest ARCHIVE_KEEP snapshots
# =====================================================================
set -euo pipefail

SHARED_DIR="${SHARED_DIR:-/shared}"
CSV_FILE="${CSV_FILE:-$SHARED_DIR/water_events.csv}"
LOCK_FILE="${LOCK_FILE:-$SHARED_DIR/.water_events.lock}"
ARCHIVE_DIR="${ARCHIVE_DIR:-$SHARED_DIR/archives}"
KEEP_ROWS="${KEEP_ROWS:-200}"
ARCHIVE_KEEP="${ARCHIVE_KEEP:-120}"   # 120 snapshots = last 2 hours

log() { echo "[log-auditor $(date '+%F %T')] $*"; }

if [ ! -f "$CSV_FILE" ]; then
  log "No ${CSV_FILE} yet, nothing to audit"
  exit 0
fi

mkdir -p "$ARCHIVE_DIR"
chmod 750 "$ARCHIVE_DIR"
touch "$LOCK_FILE"

stamp="$(date '+%Y%m%d_%H%M%S')"
snapshot="${ARCHIVE_DIR}/water_events_${stamp}.csv"

(
  flock -x 9

  # 1 + 2: snapshot and lock it
  cp "$CSV_FILE" "$snapshot"
  chmod 440 "$snapshot"

  # 3: trim active CSV to header + latest KEEP_ROWS data rows
  total_rows=$(( $(wc -l < "$CSV_FILE") - 1 ))
  if [ "$total_rows" -gt "$KEEP_ROWS" ]; then
    tmp="${CSV_FILE}.tmp"
    head -n 1 "$CSV_FILE" > "$tmp"
    tail -n +2 "$CSV_FILE" | tail -n "$KEEP_ROWS" >> "$tmp"
    chmod 644 "$tmp"
    mv -f "$tmp" "$CSV_FILE"
    log "Trimmed active CSV from ${total_rows} to ${KEEP_ROWS} rows"
  fi
) 9>"$LOCK_FILE"

log "Snapshot saved: ${snapshot} ($(stat -c '%A' "$snapshot"))"

# 4: retention, delete oldest snapshots beyond ARCHIVE_KEEP
count=$(find "$ARCHIVE_DIR" -maxdepth 1 -name 'water_events_*.csv' | wc -l)
if [ "$count" -gt "$ARCHIVE_KEEP" ]; then
  remove=$(( count - ARCHIVE_KEEP ))
  find "$ARCHIVE_DIR" -maxdepth 1 -name 'water_events_*.csv' -printf '%f\n' \
    | sort | head -n "$remove" \
    | while IFS= read -r f; do rm -f "${ARCHIVE_DIR}/${f}"; done
  log "Retention: removed ${remove} old snapshot(s)"
fi
