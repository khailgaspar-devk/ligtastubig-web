#!/usr/bin/env bash
# =====================================================================
# LigtasTubig Web - water-bridge ingest daemon
# Reads "level_cm,logic_bits,status" lines from the serial bridge (or a
# built-in storm simulator) and appends
#     epoch,timestamp,level_cm,logic_bits,status
# to the shared CSV on the tubig_data volume.
# =====================================================================
set -uo pipefail

SHARED_DIR="${SHARED_DIR:-/shared}"
CSV_FILE="${CSV_FILE:-$SHARED_DIR/water_events.csv}"
LOCK_FILE="${LOCK_FILE:-$SHARED_DIR/.water_events.lock}"
SERIAL_PORT="${SERIAL_PORT:-/dev/ttyUSB0}"
BAUD="${BAUD:-9600}"
SIMULATE_MODE="${SIMULATE_MODE:-true}"
SIM_INTERVAL="${SIM_INTERVAL:-2}"
SIM_FAULTS="${SIM_FAULTS:-true}"
HEADER="epoch,timestamp,level_cm,logic_bits,status"
LINE_REGEX='^[0-9]{1,3}\.[0-9],[01]{3},(LOW|NORMAL|WARNING|CRITICAL|FAULT)$'

log() { echo "[water-bridge $(date '+%F %T')] $*"; }

init_storage() {
  mkdir -p "$SHARED_DIR"
  chmod 755 "$SHARED_DIR"
  touch "$LOCK_FILE"
  chmod 644 "$LOCK_FILE"
  (
    flock -x 9
    if [ ! -s "$CSV_FILE" ]; then
      echo "$HEADER" > "$CSV_FILE"
    fi
  ) 9>"$LOCK_FILE"
  chmod 644 "$CSV_FILE"   # owner read/write, everyone else read-only
}

# Append one record under an exclusive lock so log-auditor never trims
# the file halfway through a write.
append_record() {
  local payload="$1"
  local epoch ts
  epoch="$(date +%s)"
  ts="$(date '+%Y-%m-%dT%H:%M:%S%z')"
  (
    flock -x 9
    echo "${epoch},${ts},${payload}" >> "$CSV_FILE"
  ) 9>"$LOCK_FILE"
}

# ---------------------------------------------------------------------
# Simulator: realistic storm-surge cycle (works on Windows 11 / Ubuntu
# with no hardware). Level is kept in tenths of a cm for integer math.
#   phase 0 = calm low water, 1 = storm rising, 2 = draining
# ---------------------------------------------------------------------
simulate() {
  local level=80        # 8.0 cm
  local phase=0
  local calm_ticks=0
  local peak=0
  log "SIMULATE_MODE=true -> generating storm surge cycle every ${SIM_INTERVAL}s"

  while true; do
    if [ "$phase" -eq 0 ]; then
      level=$(( level + (RANDOM % 5) - 2 ))
      calm_ticks=$(( calm_ticks + 1 ))
      if [ "$calm_ticks" -ge 8 ]; then
        phase=1
        calm_ticks=0
        peak=$(( 880 + (RANDOM % 90) ))   # storm peak 88.0 - 96.9 cm
        log "Storm surge started (peak target $((peak / 10)) cm)"
      fi
    fi

    if [ "$phase" -eq 1 ]; then
      # Rain intensity varies: +0.6 to +3.0 cm per tick, heavier mid-storm
      local step=$(( 6 + (RANDOM % 15) ))
      if [ "$level" -gt 300 ] && [ "$level" -lt 700 ]; then
        step=$(( step + 8 ))
      fi
      level=$(( level + step ))
      if [ "$level" -ge "$peak" ]; then
        phase=2
        log "Peak reached, flood gate open, draining"
      fi
    fi

    if [ "$phase" -eq 2 ]; then
      level=$(( level - (12 + (RANDOM % 12)) ))   # drain 1.2 - 2.3 cm per tick
      if [ "$level" -le 90 ]; then
        phase=0
        log "Tank drained back to normal"
      fi
    fi

    if [ "$level" -lt 0 ]; then level=0; fi
    if [ "$level" -gt 1000 ]; then level=1000; fi

    # Same rules the 74LS08 logic applies in hardware
    local n=0 w=0 c=0
    if [ "$level" -ge 200 ]; then n=1; fi
    if [ "$level" -ge 500 ]; then w=1; fi
    if [ "$level" -ge 800 ]; then c=1; fi
    local vw=$(( w & n ))
    local vc=$(( c & vw ))
    local status="LOW"
    if [ "$n" -eq 1 ];  then status="NORMAL"; fi
    if [ "$vw" -eq 1 ]; then status="WARNING"; fi
    if [ "$vc" -eq 1 ]; then status="CRITICAL"; fi

    # Rare simulated broken-wire fault (W wet but N reads dry)
    local bits="${vc}${vw}${n}"
    if [ "$SIM_FAULTS" = "true" ] && [ $(( RANDOM % 90 )) -eq 0 ] && [ "$level" -ge 500 ]; then
      bits="000"
      status="FAULT"
      log "Simulated sensor fault injected"
    fi

    local cm="$(( level / 10 )).$(( level % 10 ))"
    append_record "${cm},${bits},${status}"
    sleep "$SIM_INTERVAL"
  done
}

# ---------------------------------------------------------------------
# Hardware: read the Arduino serial bridge
# ---------------------------------------------------------------------
read_serial() {
  log "SIMULATE_MODE=false -> reading ${SERIAL_PORT} @ ${BAUD} baud"
  while true; do
    if [ ! -e "$SERIAL_PORT" ]; then
      log "Waiting for ${SERIAL_PORT} (is the Arduino plugged in and passed to Docker?)"
      sleep 5
      continue
    fi
    stty -F "$SERIAL_PORT" "$BAUD" cs8 -cstopb -parenb raw -echo -hupcl 2>/dev/null \
      || { log "stty failed on ${SERIAL_PORT}, retrying"; sleep 5; continue; }

    while IFS= read -r line; do
      line="${line//$'\r'/}"
      if [[ "$line" =~ $LINE_REGEX ]]; then
        append_record "$line"
      else
        if [ -n "$line" ]; then
          log "Rejected malformed line: '${line}'"
        fi
      fi
    done < "$SERIAL_PORT"

    log "Serial stream closed, reconnecting in 3s"
    sleep 3
  done
}

trap 'log "Stopping"; exit 0' SIGTERM SIGINT

init_storage
if [ "$SIMULATE_MODE" = "true" ]; then
  simulate
else
  read_serial
fi
