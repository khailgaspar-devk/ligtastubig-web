# LigtasTubig Web: Complete Build Guide

Rainwater cistern and flood-gate monitoring system that integrates three subjects:

| Subject | Layer | What it does |
|---|---|---|
| **ADELEX** | Probe array + LM358 + 74LS04/08/32 | Senses water, validates it with combinational logic, flags broken wires |
| **INTCOMP** | 3 Ubuntu 24.04 / Temurin containers | Bash serial daemon, `cron` auditor, `chmod` hardening, shared `tubig_data` volume |
| **COMPROG** | Pure Java 21 `HttpServer` | Parses the CSV, computes rise velocity, sorts surge rates, estimates overflow ETA, serves the dashboard |

### Engineering changes from the original spec (and why)

| # | Spec said | Built as | Reason |
|---|---|---|---|
| 1 | 74LS04 + 74LS08 only | **+ one 74LS32** (OR gate) | The four AND terms (VW, VC, C·W̄, W·N̄) use all 4 gates of the 74LS08. The `+` in FLT needs an OR gate. |
| 2 | One LM358 | **Two LM358s** (U1, U2) | An LM358 has only 2 comparators. N, W and C need 3. (An LM324 quad is a drop-in alternative.) |
| 3 | 10 kΩ pull-down | **100 kΩ default, calibrated** (Checkpoint 3) | Rainwater is a weak conductor. With 10 kΩ, a wet probe may stay below the 2.50 V reference and never trigger. |
| 4 | Diode prevents electrolysis | Diode kept for reverse current, **plus pulsed probe power** (jumper J1) | Any steady DC through water corrodes probes. Powering the common probe for about 50 ms every 2 s cuts it a lot. |
| 5 | `54.0` cm from hardware | Hardware reports **band heights** (0/20/50/80). The simulator reports smooth values. | Three probes can only tell which band the water is in, not an exact depth. |
| 6 | Direct `/dev/ttyUSB0` everywhere | Device mapping moved to `docker-compose.hardware.yml` | Docker Desktop on Windows cannot see USB devices without `usbipd-win`. The default compose file runs anywhere in simulate mode. |
| 7 | (not specified) | 4.7 kΩ pull-ups on the 4 Arduino input lines | 74LS and LM358 HIGH outputs (~3.4 V) are too close to the ATmega328P's 3.0 V input threshold. Pull-ups make them a clean 5 V. |
| 8 | (not specified) | `flock` on a shared lock file | Prevents `audit.sh` from trimming the CSV while `ingest.sh` is mid-write. |

---

## 1. Project directory tree

```
ligtastubig-web/
├── README.md                        # this guide
├── .gitattributes                   # forces LF line endings for scripts (Windows-safe)
├── docker-compose.yml               # 3 services + tubig_data volume (simulate mode by default)
├── docker-compose.hardware.yml      # override: real Arduino on /dev/ttyUSB0
├── hardware/
│   └── serial_bridge/
│       └── serial_bridge.ino        # Arduino Nano UART bridge, 9600 baud
├── water-bridge/
│   ├── Dockerfile                   # ubuntu:24.04
│   └── ingest.sh                    # serial daemon + storm-surge simulator
├── log-auditor/
│   ├── Dockerfile                   # ubuntu:24.04 + cron
│   ├── audit.sh                     # snapshot, chmod 440, trim to 200 rows
│   └── tubig-audit.cron             # * * * * * schedule
└── java-web-app/
    ├── Dockerfile                   # eclipse-temurin:21-jdk-noble
    └── LigtasTubigServer.java       # HttpServer backend + embedded dashboard

Runtime layout of the shared volume (tubig_data → /shared):
/shared/
├── water_events.csv                 # -rw-r--r-- (644) active log, max 200 data rows
├── .water_events.lock               # flock coordination file
└── archives/                        # drwxr-x--- (750)
    └── water_events_YYYYMMDD_HHMMSS.csv   # -r--r----- (440) per-minute snapshots, newest 120 kept
```

---

## 2. Breadboard wiring and multimeter checkpoints

### 2.1 Bill of materials

| Ref | Part | Qty | Color code / note |
|---|---|---|---|
| A1 | Arduino Nano (ATmega328P, CH340 USB) | 1 | Shows up as `/dev/ttyUSB0`. An Uno works but shows as `/dev/ttyACM0`. |
| U1, U2 | LM358 dual op-amp (DIP-8) | 2 | Used as comparators |
| U3 | 74LS04 hex inverter (DIP-14) | 1 | |
| U4 | 74LS08 quad 2-input AND (DIP-14) | 1 | |
| U5 | 74LS32 quad 2-input OR (DIP-14) | 1 | |
| D1–D3 | 1N4007 rectifier diode | 3 | Stripe = cathode |
| R1, R2 | 10 kΩ (VREF divider) | 2 | Brown-Black-Orange-Gold |
| R3–R5 | Sense pull-downs, **100 kΩ default** | 3 | Brown-Black-Yellow-Gold (keep 470 kΩ Yellow-Violet-Yellow-Gold spares for Checkpoint 3) |
| R6–R9 | LED resistors 330 Ω | 4 | Orange-Orange-Brown-Gold |
| R10–R13 | Arduino input pull-ups 4.7 kΩ | 4 | Yellow-Violet-Red-Gold |
| C1–C5 | 100 nF ceramic decoupling (code `104`) | 5 | One per IC, VCC to GND |
| C6–C8 | 10 nF ceramic (code `103`) | 3 | Across each pull-down. Filters probe-wire noise. |
| LED1–4 | 5 mm LEDs: green N, yellow VW, red VC, blue FLT | 4 | Long leg = anode |
| J1 | 3-pin header + jumper | 1 | Selects PULSE (D7) or CONT (+5 V) for the common probe |
| P0–P3 | Stainless steel probes (bolts/rods) + wire | 4 | P0 at base, P20/P50/P80 at their heights |

**Power:** Everything runs from the Nano's USB 5 V (about 70 mA total). Nano `5V` → breadboard **+ rail**, Nano `GND` → **− rail**.

### 2.2 Signal flow

```
P0 (common, base) ◄── J1 ──► D7 (PULSE) or +5V (CONT)
      │  water
P20 ──►|── S_N ──┬── R3 100k ── GND        U1A(+) ── N ──┬─► U4 / U3 logic
P50 ──►|── S_W ──┼── R4 100k ── GND        U1B(+) ── W ──┤
P80 ──►|── S_C ──┴── R5 100k ── GND        U2A(+) ── C ──┘
     D1–D3                    VREF 2.50 V ── all (−) inputs

VW  = W·N           (U4 gate 1)
VC  = C·VW          (U4 gate 2)
FLT = C·W̄ + W·N̄     (U3 inverters → U4 gates 3, 4 → U5 OR)
N, VW, VC, FLT ──► Arduino D2, D3, D4, D5 (with 4.7k pull-ups) ──► USB serial 9600
```

### 2.3 Pin-by-pin wiring table

**Probes and analog front end**

| From | To | Notes |
|---|---|---|
| Probe P0 (common, tank base) | J1 center pin | |
| J1 pin "PULSE" | Nano D7 | Deployment: probe is powered only while sampling |
| J1 pin "CONT" | + rail (5 V) | Bench/demo: always powered so the LEDs stay lit |
| Probe P20 | D1 anode | D1 cathode (stripe) → node **S_N** |
| Probe P50 | D2 anode | D2 cathode → node **S_W** |
| Probe P80 | D3 anode | D3 cathode → node **S_C** |
| S_N / S_W / S_C | R3 / R4 / R5 (100 kΩ) → − rail | Pull-downs |
| S_N / S_W / S_C | C6 / C7 / C8 (10 nF) → − rail | Noise filter, in parallel with each pull-down |
| + rail | R1 (10 kΩ) → node **VREF** | |
| VREF | R2 (10 kΩ) → − rail | VREF = 2.50 V |

**U1: LM358 #1 (comparators for N and W)**

| U1 pin | Function | Connect to |
|---|---|---|
| 1 | OUT A | Signal **N** |
| 2 | IN− A | VREF |
| 3 | IN+ A | S_N |
| 4 | GND | − rail |
| 5 | IN+ B | S_W |
| 6 | IN− B | VREF |
| 7 | OUT B | Signal **W** |
| 8 | VCC | + rail (C1 100 nF from pin 8 to pin 4) |

**U2: LM358 #2 (comparator for C, half B unused)**

| U2 pin | Function | Connect to |
|---|---|---|
| 1 | OUT A | Signal **C** |
| 2 | IN− A | VREF |
| 3 | IN+ A | S_C |
| 4 | GND | − rail |
| 5 | IN+ B | − rail (unused half parked safely) |
| 6 | IN− B | U2 pin 7 (voltage follower) |
| 7 | OUT B | U2 pin 6 only |
| 8 | VCC | + rail (C2 100 nF from pin 8 to pin 4) |

**U3: 74LS04 hex inverter**

| U3 pin | Function | Connect to |
|---|---|---|
| 1 | 1A in | W |
| 2 | 1Y out | **W̄** → U4 pin 10 |
| 3 | 2A in | N |
| 4 | 2Y out | **N̄** → U4 pin 13 |
| 5 | 3A in | N |
| 6 | 3Y out | LED1 (green) cathode. LED1 anode → R6 330 Ω → + rail |
| 7 | GND | − rail |
| 8 | 4Y out | LED2 (yellow) cathode. LED2 anode → R7 330 Ω → + rail |
| 9 | 4A in | VW |
| 10 | 5Y out | LED3 (red) cathode. LED3 anode → R8 330 Ω → + rail |
| 11 | 5A in | VC |
| 12 | 6Y out | LED4 (blue) cathode. LED4 anode → R9 330 Ω → + rail |
| 13 | 6A in | FLT |
| 14 | VCC | + rail (C3 100 nF to pin 7) |

> The LEDs are **sink-driven**. When a signal is HIGH, the inverter output goes LOW and pulls current through the LED. A 74LS output can sink 8 mA but can source only a fraction of a mA, so this is how to get bright LEDs from TTL. It also puts all 6 inverters to use.

**U4: 74LS08 quad AND**

| U4 pin | Function | Connect to |
|---|---|---|
| 1 | 1A | W |
| 2 | 1B | N |
| 3 | 1Y | **VW** → U4 pin 5, U3 pin 9, Nano D3 |
| 4 | 2A | C |
| 5 | 2B | VW (from pin 3) |
| 6 | 2Y | **VC** → U3 pin 11, Nano D4 |
| 7 | GND | − rail |
| 8 | 3Y | **T1 = C·W̄** → U5 pin 1 |
| 9 | 3A | C |
| 10 | 3B | W̄ (U3 pin 2) |
| 11 | 4Y | **T2 = W·N̄** → U5 pin 2 |
| 12 | 4A | W |
| 13 | 4B | N̄ (U3 pin 4) |
| 14 | VCC | + rail (C4 100 nF to pin 7) |

**U5: 74LS32 quad OR**

| U5 pin | Function | Connect to |
|---|---|---|
| 1 | 1A | T1 (U4 pin 8) |
| 2 | 1B | T2 (U4 pin 11) |
| 3 | 1Y | **FLT** → U3 pin 13, Nano D5 |
| 4, 5, 9, 10, 12, 13 | Unused inputs | − rail (unused TTL inputs must not float) |
| 6, 8, 11 | Unused outputs | Leave unconnected |
| 7 | GND | − rail |
| 14 | VCC | + rail (C5 100 nF to pin 7) |

**Arduino Nano**

| Nano pin | Signal | Extra |
|---|---|---|
| D2 | N (U1 pin 1) | R10 4.7 kΩ from D2 to + rail |
| D3 | VW (U4 pin 3) | R11 4.7 kΩ to + rail |
| D4 | VC (U4 pin 6) | R12 4.7 kΩ to + rail |
| D5 | FLT (U5 pin 3) | R13 4.7 kΩ to + rail |
| D7 | Probe excite | → J1 "PULSE" pin |
| 5V | + rail | |
| GND | − rail | |
| USB | Laptop/PC | Power + serial |

### 2.4 Logic truth table (what each probe combination must produce)

| Wet probes (N W C) | VW | VC | FLT | logic_bits [C\|W\|N] | Status | Meaning |
|---|---|---|---|---|---|---|
| 0 0 0 | 0 | 0 | 0 | `000` | LOW | Below 20 cm |
| 1 0 0 | 0 | 0 | 0 | `001` | NORMAL | 20–50 cm |
| 1 1 0 | 1 | 0 | 0 | `011` | WARNING | 50–80 cm |
| 1 1 1 | 1 | 1 | 0 | `111` | CRITICAL | Above 80 cm |
| 0 1 0 | 0 | 0 | 1 | `000` | FAULT | W wet but N dry: splash or broken N wire |
| 0 0 1 | 0 | 0 | 1 | `000` | FAULT | C wet but W dry: splash or broken W wire |
| 0 1 1 | 0 | 0 | 1 | `000` | FAULT | N wire broken |
| 1 0 1 | 0 | 0 | 1 | `001` | FAULT | W wire broken |

VC requires VW, and VW requires N, so a splash on an upper probe can never raise a false WARNING or CRITICAL. It shows up as FAULT instead.

### 2.5 Multimeter test checkpoints

Do these **in order** with J1 on **CONT**. Black lead on the − rail unless stated.

| # | Measure | Mode | Expected | If wrong |
|---|---|---|---|---|
| CP1 | + rail | DC V | 4.75–5.25 V | Check USB cable/port, look for shorts |
| CP2 | VREF node | DC V | 2.45–2.55 V | R1/R2 values swapped or wrong |
| CP3 | **Water resistance**: P0 and P20 in a cup of your actual rainwater, 2 cm apart, **circuit unplugged** | Ω | Note it as R<sub>w</sub> | Pick pull-down: **R<sub>pd</sub> ≥ 2.3 × R<sub>w</sub>**. R<sub>w</sub> ≤ 40 kΩ → 100 kΩ. R<sub>w</sub> ≤ 200 kΩ → 470 kΩ. |
| CP4 | S_N with P20 **dry** | DC V | < 0.2 V | Pull-down missing |
| CP5 | S_N with P0 + P20 **wet** | DC V | ≥ 3.0 V (≈ 4.3 V × R<sub>pd</sub>/(R<sub>pd</sub>+R<sub>w</sub>)) | Raise pull-down (CP3), check diode direction |
| CP6 | U1 pin 1 (N) dry / wet | DC V | < 0.2 V / ≥ 4.5 V (pulled up by R10) | Check U1 pins 2/3 wiring |
| CP7 | U3 pin 2 (W̄) vs U1 pin 7 (W) | DC V | Always opposite (one < 0.4 V, other > 2.7 V) | U3 power (pins 7/14) |
| CP8 | Wet P20 then P50: U4 pin 3 (VW) | DC V | ≥ 4.5 V only when **both** wet | U4 pins 1/2 |
| CP9 | Wet all: U4 pin 6 (VC) | DC V | ≥ 4.5 V, red LED on | U4 pins 4/5 |
| CP10 | **Fault test**: wet P50 only (lift the P20 wire) | DC V | U5 pin 3 (FLT) ≥ 4.5 V, blue LED on | U4 pins 11–13, U5 |
| CP11 | Across any lit LED's 330 Ω | DC V | ≈ 2.3–2.7 V (≈ 7–8 mA) | LED reversed |
| CP12 | J1 on PULSE, meter on D7 | DC V | Flickers ≈ 0.1–0.3 V average (5 V for 50 ms every 2 s) | `PULSE_PROBE` setting in the sketch |

> **Analog note:** A wet probe can push the comparator's + input above the LM358's common-mode limit (VCC − 1.5 V = 3.5 V). That's fine because the − input (2.50 V) stays inside the range, and the LM358 still outputs the correct state. Don't raise VREF above 3.5 V.

---

## 3. Complete source code

Every file is listed in full and matches the files in this folder.

### 3.1 `hardware/serial_bridge/serial_bridge.ino`

````cpp
/*
 * LigtasTubig Web - UART Serial Bridge (Arduino Nano / Uno, ATmega328P)
 * ---------------------------------------------------------------------
 * The microcontroller does NOT make the water-level decisions. The LM358
 * comparators and the 74LS04 / 74LS08 / 74LS32 logic do that in hardware.
 * This sketch only:
 *   1. Briefly powers the common probe (anti-electrolysis pulsing),
 *   2. Samples the validated logic pins several times (majority vote),
 *   3. Prints one CSV line every 2 seconds at 9600 baud:
 *
 *        level_cm,logic_bits,status        e.g.  50.0,011,WARNING
 *
 *   logic_bits = [C|W|N] = VC, VW, N  (validated critical, validated
 *   warning, raw normal). level_cm is the height of the highest validated
 *   probe that is wet (0.0 / 20.0 / 50.0 / 80.0). Three probes can only
 *   report which band the water is in, not an exact depth.
 *
 * Pin map
 *   D2  <- N   (LM358 U1A output, raw Normal probe @ 20 cm)
 *   D3  <- VW  (74LS08 gate A output, W AND N)
 *   D4  <- VC  (74LS08 gate B output, C AND VW)
 *   D5  <- FLT (74LS32 gate A output, sensor fault)
 *   D7  -> PROBE_EXCITE (common probe drive, used when jumper J1 = PULSE)
 *   D13 -> on-board LED, blinks once per sample (heartbeat)
 */

const uint8_t PIN_N      = 2;
const uint8_t PIN_VW     = 3;
const uint8_t PIN_VC     = 4;
const uint8_t PIN_FLT    = 5;
const uint8_t PIN_EXCITE = 7;
const uint8_t PIN_HEART  = LED_BUILTIN;

// true  = jumper J1 on PULSE: probe gets 5 V only during sampling (deployment)
// false = jumper J1 on CONT : probe is tied to +5 V permanently (bench demo)
const bool PULSE_PROBE = true;

const unsigned long SAMPLE_PERIOD_MS = 2000;  // one CSV line every 2 s
const unsigned long SETTLE_MS        = 30;    // comparator + gate settle time
const uint8_t       VOTES            = 5;     // samples per reading
const unsigned long VOTE_GAP_MS      = 4;     // gap between votes

unsigned long lastSample = 0;

void setup() {
  pinMode(PIN_N,   INPUT);
  pinMode(PIN_VW,  INPUT);
  pinMode(PIN_VC,  INPUT);
  pinMode(PIN_FLT, INPUT);
  pinMode(PIN_EXCITE, OUTPUT);
  pinMode(PIN_HEART,  OUTPUT);
  digitalWrite(PIN_EXCITE, PULSE_PROBE ? LOW : HIGH);
  digitalWrite(PIN_HEART, LOW);
  Serial.begin(9600);
}

// Majority vote: returns 1 if the pin read HIGH in more than half the votes.
uint8_t vote(uint8_t counts) {
  if (counts > VOTES / 2) {
    return 1;
  }
  return 0;
}

void loop() {
  unsigned long now = millis();
  if (now - lastSample < SAMPLE_PERIOD_MS) {
    return;
  }
  lastSample = now;

  digitalWrite(PIN_HEART, HIGH);
  if (PULSE_PROBE) {
    digitalWrite(PIN_EXCITE, HIGH);
  }
  delay(SETTLE_MS);

  uint8_t cN = 0, cVW = 0, cVC = 0, cFLT = 0;
  for (uint8_t i = 0; i < VOTES; i++) {
    cN   += digitalRead(PIN_N);
    cVW  += digitalRead(PIN_VW);
    cVC  += digitalRead(PIN_VC);
    cFLT += digitalRead(PIN_FLT);
    delay(VOTE_GAP_MS);
  }

  if (PULSE_PROBE) {
    digitalWrite(PIN_EXCITE, LOW);
  }
  digitalWrite(PIN_HEART, LOW);

  uint8_t n   = vote(cN);
  uint8_t vw  = vote(cVW);
  uint8_t vc  = vote(cVC);
  uint8_t flt = vote(cFLT);

  // Level = highest validated probe that is wet.
  float level = 0.0;
  if (n == 1)  { level = 20.0; }
  if (vw == 1) { level = 50.0; }
  if (vc == 1) { level = 80.0; }

  // Status priority: FAULT > CRITICAL > WARNING > NORMAL > LOW
  const char *status = "LOW";
  if (n == 1)   { status = "NORMAL"; }
  if (vw == 1)  { status = "WARNING"; }
  if (vc == 1)  { status = "CRITICAL"; }
  if (flt == 1) { status = "FAULT"; }

  Serial.print(level, 1);
  Serial.print(',');
  Serial.print(vc);
  Serial.print(vw);
  Serial.print(n);
  Serial.print(',');
  Serial.println(status);
}
````

### 3.2 `docker-compose.yml`

````yaml
name: ligtastubig

services:
  water-bridge:
    build: ./water-bridge
    container_name: water-bridge
    restart: unless-stopped
    environment:
      SIMULATE_MODE: "true"        # set to "false" with real hardware (see docker-compose.hardware.yml)
      SERIAL_PORT: /dev/ttyUSB0
      BAUD: "9600"
      SIM_INTERVAL: "2"
      SIM_FAULTS: "true"
      TZ: Asia/Manila
    volumes:
      - tubig_data:/shared

  log-auditor:
    build: ./log-auditor
    container_name: log-auditor
    restart: unless-stopped
    depends_on:
      - water-bridge
    environment:
      KEEP_ROWS: "200"
      ARCHIVE_KEEP: "120"
      TZ: Asia/Manila
    volumes:
      - tubig_data:/shared

  java-web-app:
    build: ./java-web-app
    container_name: java-web-app
    restart: unless-stopped
    depends_on:
      - water-bridge
    environment:
      CSV_PATH: /shared/water_events.csv
      PORT: "8080"
      TZ: Asia/Manila
    ports:
      - "8080:8080"
    volumes:
      - tubig_data:/shared:ro      # read-only: the web app can never alter the logs
    healthcheck:
      test: ["CMD-SHELL", "bash -c 'exec 3<>/dev/tcp/127.0.0.1/8080' || exit 1"]
      interval: 15s
      timeout: 3s
      retries: 3

volumes:
  tubig_data:
````

### 3.3 `docker-compose.hardware.yml`

````yaml
# Override file for REAL hardware (Ubuntu host, or Windows 11 + WSL2 with usbipd-win).
# Usage:  docker compose -f docker-compose.yml -f docker-compose.hardware.yml up -d --build
services:
  water-bridge:
    environment:
      SIMULATE_MODE: "false"
    devices:
      - /dev/ttyUSB0:/dev/ttyUSB0
````

### 3.4 `water-bridge/Dockerfile`

````dockerfile
FROM ubuntu:24.04

ENV DEBIAN_FRONTEND=noninteractive \
    TZ=Asia/Manila

# tzdata: local timestamps | coreutils: stty | util-linux: flock
RUN apt-get update \
 && apt-get install -y --no-install-recommends tzdata coreutils util-linux \
 && rm -rf /var/lib/apt/lists/*

COPY ingest.sh /usr/local/bin/ingest.sh
# Strip Windows CRLF line endings (in case the repo was cloned on Windows)
RUN sed -i 's/\r$//' /usr/local/bin/ingest.sh \
 && chmod 755 /usr/local/bin/ingest.sh

VOLUME ["/shared"]
CMD ["/usr/local/bin/ingest.sh"]
````

### 3.5 `log-auditor/Dockerfile`

````dockerfile
FROM ubuntu:24.04

ENV DEBIAN_FRONTEND=noninteractive \
    TZ=Asia/Manila

RUN apt-get update \
 && apt-get install -y --no-install-recommends cron tzdata util-linux findutils \
 && rm -rf /var/lib/apt/lists/*

COPY audit.sh /usr/local/bin/audit.sh
COPY tubig-audit.cron /etc/cron.d/tubig-audit

# CRLF cleanup + permission hardening:
#   audit.sh  -> 750 (only root can run/read it)
#   cron file -> 644 (cron ignores cron.d files that are group/world writable)
RUN sed -i 's/\r$//' /usr/local/bin/audit.sh /etc/cron.d/tubig-audit \
 && chmod 750 /usr/local/bin/audit.sh \
 && chmod 644 /etc/cron.d/tubig-audit \
 && touch /var/log/tubig-audit.log

VOLUME ["/shared"]

# Start cron in the background and stream its log to `docker logs`
CMD ["bash", "-c", "cron && echo '[log-auditor] cron started, audit.sh runs every minute' && tail -F /var/log/tubig-audit.log"]
````

### 3.6 `java-web-app/Dockerfile`

````dockerfile
FROM eclipse-temurin:21-jdk-noble

ENV TZ=Asia/Manila \
    CSV_PATH=/shared/water_events.csv \
    PORT=8080

WORKDIR /app
COPY LigtasTubigServer.java /app/LigtasTubigServer.java

# Compile at build time so syntax errors fail the build, not the demo
RUN javac -d /app/classes /app/LigtasTubigServer.java

EXPOSE 8080
CMD ["java", "-cp", "/app/classes", "LigtasTubigServer"]
````

### 3.7 `water-bridge/ingest.sh`

````bash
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
````

### 3.8 `log-auditor/audit.sh`

````bash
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
````

### 3.9 `log-auditor/tubig-audit.cron`

````text
# /etc/cron.d/tubig-audit  (cron does not inherit Docker env vars, so set them here)
SHELL=/bin/bash
PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
TZ=Asia/Manila
* * * * * root /usr/local/bin/audit.sh >> /var/log/tubig-audit.log 2>&1
````

### 3.10 `.gitattributes`

````text
# Keep Linux line endings for scripts even when cloned on Windows
*.sh   text eol=lf
*.cron text eol=lf
*.yml  text eol=lf
Dockerfile text eol=lf
````

### 3.11 `java-web-app/LigtasTubigServer.java`

````java
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.Executors;

/**
 * LigtasTubig Web - Java 21 backend (standard library only).
 *
 *   GET /               -> dark-mode dashboard (HTML + CSS + JS)
 *   GET /api/telemetry  -> JSON analytics computed from /shared/water_events.csv
 *
 * CSV format (written by water-bridge):
 *   epoch,timestamp,level_cm,logic_bits,status
 *
 * Compile:  javac -d classes LigtasTubigServer.java
 * Run:      java -cp classes LigtasTubigServer
 */
public class LigtasTubigServer {

    // ---------------- configuration ----------------
    static final double TANK_HEIGHT_CM = 100.0;   // overflow height
    static final double NORMAL_CM = 20.0;
    static final double WARNING_CM = 50.0;
    static final double CRITICAL_CM = 80.0;
    static final long VELOCITY_WINDOW_SEC = 30;   // current velocity looks back 30 s
    static final long STALE_AFTER_SEC = 10;       // no new data for 10 s = stale
    static final int RECENT_EVENTS = 10;

    static String csvPath = "/shared/water_events.csv";

    // ---------------- parallel ArrayLists (one row = same index) ----------------
    static ArrayList<Long> epochs = new ArrayList<>();
    static ArrayList<String> timestamps = new ArrayList<>();
    static ArrayList<Double> levels = new ArrayList<>();
    static ArrayList<String> logicBits = new ArrayList<>();
    static ArrayList<String> statuses = new ArrayList<>();

    public static void main(String[] args) throws IOException {
        String envPath = System.getenv("CSV_PATH");
        if (envPath != null && !envPath.isBlank()) {
            csvPath = envPath;
        }
        int port = 8080;
        String envPort = System.getenv("PORT");
        if (envPort != null && !envPort.isBlank()) {
            port = Integer.parseInt(envPort.trim());
        }

        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
        server.createContext("/api/telemetry", new TelemetryHandler());
        server.createContext("/", new DashboardHandler());
        server.setExecutor(Executors.newFixedThreadPool(4));
        server.start();

        System.out.println("[java-web-app] LigtasTubig Web running on http://localhost:" + port);
        System.out.println("[java-web-app] Reading telemetry from " + csvPath);
    }

    // =====================================================================
    // 1. CSV parsing with BufferedReader
    // =====================================================================
    static synchronized boolean loadCsv() {
        epochs.clear();
        timestamps.clear();
        levels.clear();
        logicBits.clear();
        statuses.clear();

        File file = new File(csvPath);
        if (!file.exists()) {
            return false;
        }

        try (BufferedReader reader = new BufferedReader(new FileReader(file, StandardCharsets.UTF_8))) {
            String line;
            boolean firstLine = true;
            while ((line = reader.readLine()) != null) {
                if (firstLine) {
                    firstLine = false;
                    if (line.startsWith("epoch")) {
                        continue;   // skip header
                    }
                }
                String[] parts = line.trim().split(",");
                if (parts.length != 5) {
                    continue;       // skip malformed or half-written line
                }
                try {
                    long epoch = Long.parseLong(parts[0]);
                    double level = Double.parseDouble(parts[2]);
                    epochs.add(epoch);
                    timestamps.add(parts[1]);
                    levels.add(level);
                    logicBits.add(parts[3]);
                    statuses.add(parts[4]);
                } catch (NumberFormatException e) {
                    // ignore corrupted row
                }
            }
        } catch (IOException e) {
            System.err.println("[java-web-app] Could not read CSV: " + e.getMessage());
            return false;
        }
        return true;
    }

    // =====================================================================
    // 2. Analytics: rise velocity, peak surge (Arrays.sort), overflow ETA
    // =====================================================================
    static synchronized String buildTelemetryJson() {
        boolean fileFound = loadCsv();
        int count = epochs.size();
        long now = System.currentTimeMillis() / 1000L;

        StringBuilder json = new StringBuilder();
        json.append("{");
        json.append("\"fileFound\":").append(fileFound).append(",");
        json.append("\"serverEpoch\":").append(now).append(",");
        json.append("\"tankHeightCm\":").append(fmt(TANK_HEIGHT_CM)).append(",");
        json.append("\"thresholds\":{\"normal\":").append(fmt(NORMAL_CM))
            .append(",\"warning\":").append(fmt(WARNING_CM))
            .append(",\"critical\":").append(fmt(CRITICAL_CM)).append("},");
        json.append("\"totalReadings\":").append(count).append(",");

        if (count == 0) {
            json.append("\"stale\":true,\"ageSeconds\":-1,\"latest\":null,");
            json.append("\"velocityCmPerMin\":0,\"peakSurgeCmPerMin\":0,\"surgeSamples\":0,");
            json.append("\"overflowEtaSeconds\":-1,\"recent\":[]}");
            return json.toString();
        }

        int last = count - 1;
        long age = now - epochs.get(last);
        boolean stale = false;
        if (age > STALE_AFTER_SEC) {
            stale = true;
        }

        // --- velocity between every pair of consecutive readings (cm/min) ---
        double[] surgeBuffer = new double[count];
        int surgeCount = 0;
        for (int i = 1; i < count; i++) {
            if (statuses.get(i).equals("FAULT")) {
                continue;
            }
            if (statuses.get(i - 1).equals("FAULT")) {
                continue;
            }
            double minutes = (epochs.get(i) - epochs.get(i - 1)) / 60.0;
            if (minutes <= 0) {
                continue;
            }
            double velocity = (levels.get(i) - levels.get(i - 1)) / minutes;
            if (velocity > 0) {
                surgeBuffer[surgeCount] = velocity;
                surgeCount++;
            }
        }

        // --- rank positive surge rates with Arrays.sort, peak = largest ---
        double[] surges = Arrays.copyOf(surgeBuffer, surgeCount);
        Arrays.sort(surges);
        double peakSurge = 0.0;
        if (surges.length > 0) {
            peakSurge = surges[surges.length - 1];
        }

        // --- current velocity over the last VELOCITY_WINDOW_SEC ---
        int latestGood = last;
        while (latestGood > 0 && statuses.get(latestGood).equals("FAULT")) {
            latestGood--;
        }
        int start = latestGood;
        for (int i = latestGood - 1; i >= 0; i--) {
            if (epochs.get(latestGood) - epochs.get(i) > VELOCITY_WINDOW_SEC) {
                break;
            }
            if (!statuses.get(i).equals("FAULT")) {
                start = i;
            }
        }
        double currentVelocity = 0.0;
        double windowMinutes = (epochs.get(latestGood) - epochs.get(start)) / 60.0;
        if (windowMinutes > 0) {
            currentVelocity = (levels.get(latestGood) - levels.get(start)) / windowMinutes;
        }

        // --- overflow ETA ---
        double currentLevel = levels.get(latestGood);
        long etaSeconds = -1;
        if (currentVelocity > 0.05) {
            if (currentLevel < TANK_HEIGHT_CM) {
                double minutesLeft = (TANK_HEIGHT_CM - currentLevel) / currentVelocity;
                etaSeconds = Math.round(minutesLeft * 60.0);
            }
        }
        if (currentLevel >= TANK_HEIGHT_CM) {
            etaSeconds = 0;
        }

        json.append("\"stale\":").append(stale).append(",");
        json.append("\"ageSeconds\":").append(age).append(",");
        json.append("\"latest\":").append(rowJson(last)).append(",");
        json.append("\"velocityCmPerMin\":").append(fmt(currentVelocity)).append(",");
        json.append("\"peakSurgeCmPerMin\":").append(fmt(peakSurge)).append(",");
        json.append("\"surgeSamples\":").append(surgeCount).append(",");
        json.append("\"overflowEtaSeconds\":").append(etaSeconds).append(",");

        // --- 10 most recent events, newest first ---
        json.append("\"recent\":[");
        int shown = 0;
        for (int i = last; i >= 0; i--) {
            if (shown >= RECENT_EVENTS) {
                break;
            }
            if (shown > 0) {
                json.append(",");
            }
            json.append(rowJson(i));
            shown++;
        }
        json.append("]}");
        return json.toString();
    }

    static String rowJson(int i) {
        return "{\"epoch\":" + epochs.get(i)
            + ",\"timestamp\":\"" + escapeJson(timestamps.get(i)) + "\""
            + ",\"levelCm\":" + fmt(levels.get(i))
            + ",\"bits\":\"" + escapeJson(logicBits.get(i)) + "\""
            + ",\"status\":\"" + escapeJson(statuses.get(i)) + "\"}";
    }

    static String fmt(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return "0";
        }
        return String.format(Locale.US, "%.2f", value);
    }

    static String escapeJson(String text) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '"' || ch == '\\') {
                out.append('\\').append(ch);
                continue;
            }
            if (ch < 0x20) {
                out.append(' ');
                continue;
            }
            out.append(ch);
        }
        return out.toString();
    }

    // =====================================================================
    // 3. HTTP handlers
    // =====================================================================
    static void send(HttpExchange exchange, int code, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    static class TelemetryHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!exchange.getRequestMethod().equals("GET")) {
                send(exchange, 405, "application/json", "{\"error\":\"method not allowed\"}");
                return;
            }
            if (!exchange.getRequestURI().getPath().equals("/api/telemetry")) {
                send(exchange, 404, "application/json", "{\"error\":\"not found\"}");
                return;
            }
            send(exchange, 200, "application/json; charset=utf-8", buildTelemetryJson());
        }
    }

    static class DashboardHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!exchange.getRequestMethod().equals("GET")) {
                send(exchange, 405, "text/plain", "Method not allowed");
                return;
            }
            String path = exchange.getRequestURI().getPath();
            if (!path.equals("/") && !path.equals("/index.html")) {
                send(exchange, 404, "text/plain", "Not found");
                return;
            }
            send(exchange, 200, "text/html; charset=utf-8", DASHBOARD_HTML);
        }
    }

    // =====================================================================
    // 4. Dark-mode responsive dashboard (polls /api/telemetry every 2 s)
    // =====================================================================
    static final String DASHBOARD_HTML = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>LigtasTubig Web - Cistern and Flood-Gate Monitor</title>
<style>
  :root {
    --bg: #07090d; --card: #0f141d; --line: #1d2533; --text: #e6ebf2; --muted: #8b97a8;
    --low: #64748b; --normal: #22c55e; --warning: #f59e0b; --critical: #ef4444; --fault: #a855f7;
    --water: #0ea5e9;
  }
  * { box-sizing: border-box; }
  body { margin: 0; background: var(--bg); color: var(--text);
         font-family: system-ui, -apple-system, "Segoe UI", Roboto, sans-serif; }
  header { display: flex; flex-wrap: wrap; gap: 12px; justify-content: space-between; align-items: center;
           padding: 18px 24px; border-bottom: 1px solid var(--line); }
  h1 { margin: 0; font-size: 22px; letter-spacing: 0.3px; }
  h1 span { color: var(--water); }
  .sub { color: var(--muted); font-size: 13px; margin-top: 2px; }
  .pill { padding: 6px 12px; border-radius: 999px; font-size: 13px; font-weight: 600; border: 1px solid var(--line); }
  .pill.live { color: var(--normal); border-color: #14532d; }
  .pill.stale { color: var(--warning); border-color: #78350f; }
  .pill.offline { color: var(--critical); border-color: #7f1d1d; }
  main { max-width: 1200px; margin: 0 auto; padding: 24px; display: grid; gap: 20px;
         grid-template-columns: minmax(260px, 340px) 1fr; }
  main > * { min-width: 0; }
  @media (max-width: 820px) { main { grid-template-columns: 1fr; padding: 16px; } }
  .card { background: var(--card); border: 1px solid var(--line); border-radius: 16px; padding: 20px; }
  .card h2 { margin: 0 0 14px; font-size: 14px; color: var(--muted); font-weight: 600;
             text-transform: uppercase; letter-spacing: 1px; }

  /* ---- tank gauge ---- */
  .tank-wrap { display: flex; gap: 14px; align-items: stretch; }
  .tank { position: relative; flex: 1; height: 380px; border: 2px solid #2a3547; border-top: none;
          border-radius: 0 0 18px 18px; overflow: hidden; background: #0a0e15; }
  .water { position: absolute; left: 0; right: 0; bottom: 0; height: 0%;
           background: linear-gradient(180deg, rgba(14,165,233,0.85), rgba(3,105,161,0.95));
           transition: height 1.4s ease, background 0.6s ease; }
  .water::before { content: ""; position: absolute; top: 0; left: 0; right: 0; height: 4px;
           background: rgba(255,255,255,0.55); animation: shimmer 2.4s ease-in-out infinite; }
  .water.warning { background: linear-gradient(180deg, rgba(245,158,11,0.8), rgba(180,83,9,0.95)); }
  .water.critical { background: linear-gradient(180deg, rgba(239,68,68,0.85), rgba(153,27,27,0.95)); }
  @keyframes shimmer { 0%, 100% { opacity: 0.25; } 50% { opacity: 0.8; } }
  .marker { position: absolute; left: 0; right: 0; border-top: 1px dashed; z-index: 2; }
  .marker span { position: absolute; right: 6px; top: -20px; font-size: 11px; font-weight: 600;
                 background: rgba(7,9,13,0.8); padding: 1px 6px; border-radius: 4px; }
  .m20 { bottom: 20%; border-color: var(--normal); color: var(--normal); }
  .m50 { bottom: 50%; border-color: var(--warning); color: var(--warning); }
  .m80 { bottom: 80%; border-color: var(--critical); color: var(--critical); }
  .tank-level { position: absolute; left: 0; right: 0; top: 12px; text-align: center; z-index: 3;
                font-size: 30px; font-weight: 700; text-shadow: 0 2px 8px #000; }
  .scale { display: flex; flex-direction: column; justify-content: space-between; font-size: 11px;
           color: var(--muted); height: 380px; text-align: right; }

  /* ---- metrics ---- */
  .grid { display: grid; gap: 16px; grid-template-columns: repeat(auto-fit, minmax(200px, 1fr)); }
  .metric .value { font-size: 32px; font-weight: 700; line-height: 1.1; }
  .metric .unit { font-size: 14px; color: var(--muted); font-weight: 500; }
  .metric .hint { margin-top: 6px; font-size: 12px; color: var(--muted); }
  .status-badge { display: inline-block; padding: 6px 14px; border-radius: 10px; font-weight: 700;
                  font-size: 22px; letter-spacing: 1px; }
  .s-LOW { color: var(--low); } .s-NORMAL { color: var(--normal); } .s-WARNING { color: var(--warning); }
  .s-CRITICAL { color: var(--critical); } .s-FAULT { color: var(--fault); }
  .bg-LOW { background: rgba(100,116,139,0.15); } .bg-NORMAL { background: rgba(34,197,94,0.12); }
  .bg-WARNING { background: rgba(245,158,11,0.14); } .bg-CRITICAL { background: rgba(239,68,68,0.16); }
  .bg-FAULT { background: rgba(168,85,247,0.16); }
  .bits { display: flex; gap: 8px; }
  .bit { flex: 1; text-align: center; border-radius: 10px; padding: 8px 0; border: 1px solid var(--line);
         font-family: ui-monospace, Menlo, Consolas, monospace; }
  .bit b { display: block; font-size: 26px; }
  .bit small { color: var(--muted); font-size: 11px; }
  .bit.on { background: rgba(14,165,233,0.18); border-color: var(--water); color: #7dd3fc; }
  .banner { display: none; margin-bottom: 16px; padding: 12px 16px; border-radius: 12px; font-weight: 600; }
  .banner.show { display: block; }
  .banner.fault { background: rgba(168,85,247,0.15); border: 1px solid var(--fault); color: #d8b4fe; }
  .banner.critical { background: rgba(239,68,68,0.15); border: 1px solid var(--critical); color: #fca5a5; }

  /* ---- events table ---- */
  .table-wrap { overflow-x: auto; }
  table { width: 100%; border-collapse: collapse; font-size: 14px; }
  th, td { padding: 10px 12px; text-align: left; border-bottom: 1px solid var(--line); white-space: nowrap; }
  th { color: var(--muted); font-weight: 600; font-size: 12px; text-transform: uppercase; letter-spacing: 1px; }
  td.mono { font-family: ui-monospace, Menlo, Consolas, monospace; }
  .full { grid-column: 1 / -1; }
  footer { text-align: center; color: var(--muted); font-size: 12px; padding: 8px 0 28px; }
</style>
</head>
<body>
<header>
  <div>
    <h1>Ligtas<span>Tubig</span> Web</h1>
    <div class="sub">Rainwater cistern and flood-gate monitor · ADELEX · INTCOMP · COMPROG</div>
  </div>
  <div id="conn" class="pill offline">CONNECTING</div>
</header>

<main>
  <section class="card">
    <h2>Cistern Level</h2>
    <div class="tank-wrap">
      <div class="scale"><span>100</span><span>80</span><span>60</span><span>40</span><span>20</span><span>0 cm</span></div>
      <div class="tank">
        <div class="tank-level" id="tankLevel">-- cm</div>
        <div class="marker m80"><span>80 cm CRITICAL</span></div>
        <div class="marker m50"><span>50 cm WARNING</span></div>
        <div class="marker m20"><span>20 cm NORMAL</span></div>
        <div class="water" id="water"></div>
      </div>
    </div>
  </section>

  <section>
    <div id="banner" class="banner"></div>
    <div class="grid">
      <div class="card metric">
        <h2>Status</h2>
        <div id="status" class="status-badge s-LOW bg-LOW">--</div>
        <div class="hint" id="updated">Waiting for data...</div>
      </div>
      <div class="card metric">
        <h2>74LS08 Logic [C|W|N]</h2>
        <div class="bits">
          <div class="bit" id="bitC"><b>0</b><small>C · VC</small></div>
          <div class="bit" id="bitW"><b>0</b><small>W · VW</small></div>
          <div class="bit" id="bitN"><b>0</b><small>N</small></div>
        </div>
      </div>
      <div class="card metric">
        <h2>Rise Velocity</h2>
        <div class="value" id="velocity">0.00 <span class="unit">cm/min</span></div>
        <div class="hint">Change over the last 30 seconds</div>
      </div>
      <div class="card metric">
        <h2>Peak Surge Rate</h2>
        <div class="value" id="peak">0.00 <span class="unit">cm/min</span></div>
        <div class="hint" id="peakHint">Highest of 0 sorted surge samples</div>
      </div>
      <div class="card metric">
        <h2>Overflow Countdown</h2>
        <div class="value" id="eta">--:--</div>
        <div class="hint" id="etaHint">Time until the 100 cm rim at current rate</div>
      </div>
      <div class="card metric">
        <h2>Readings Loaded</h2>
        <div class="value" id="count">0</div>
        <div class="hint">Active CSV is trimmed to 200 rows every minute</div>
      </div>
    </div>
  </section>

  <section class="card full">
    <h2>10 Most Recent Hardware Events</h2>
    <div class="table-wrap">
      <table>
        <thead><tr><th>Time</th><th>Level</th><th>[C|W|N]</th><th>Status</th></tr></thead>
        <tbody id="events"><tr><td colspan="4">No events yet</td></tr></tbody>
      </table>
    </div>
  </section>
</main>
<footer>Pure Java 21 HttpServer · polling /api/telemetry every 2 s</footer>

<script>
  var etaSeconds = -1;
  var STATUSES = ["LOW", "NORMAL", "WARNING", "CRITICAL", "FAULT"];

  function safeStatus(s) {
    if (STATUSES.indexOf(s) >= 0) { return s; }
    return "LOW";
  }

  // "2026-11-26T18:12:02+0800" -> "2026-11-26 18:12:02"
  function niceTime(ts) {
    return String(ts).replace("T", " ").substring(0, 19);
  }

  function setConn(kind, text) {
    var el = document.getElementById("conn");
    el.className = "pill " + kind;
    el.textContent = text;
  }

  function formatEta(sec) {
    if (sec < 0) { return "--:--"; }
    var m = Math.floor(sec / 60);
    var s = sec % 60;
    return String(m).padStart(2, "0") + ":" + String(s).padStart(2, "0");
  }

  function setBit(id, value) {
    var el = document.getElementById(id);
    el.querySelector("b").textContent = value;
    el.className = value === "1" ? "bit on" : "bit";
  }

  function render(d) {
    document.getElementById("count").textContent = d.totalReadings;

    if (!d.latest) {
      setConn("offline", d.fileFound ? "NO DATA" : "NO CSV");
      return;
    }
    if (d.stale) {
      setConn("stale", "STALE " + d.ageSeconds + "s");
    } else {
      setConn("live", "LIVE");
    }

    var st = safeStatus(d.latest.status);
    var level = Number(d.latest.levelCm);
    var pct = Math.max(0, Math.min(100, (level / d.tankHeightCm) * 100));

    var water = document.getElementById("water");
    water.style.height = pct + "%";
    water.className = "water";
    if (st === "WARNING") { water.className = "water warning"; }
    if (st === "CRITICAL") { water.className = "water critical"; }
    document.getElementById("tankLevel").textContent = level.toFixed(1) + " cm";

    var badge = document.getElementById("status");
    badge.textContent = st;
    badge.className = "status-badge s-" + st + " bg-" + st;
    document.getElementById("updated").textContent = "Last reading: " + niceTime(d.latest.timestamp);

    var bits = String(d.latest.bits);
    setBit("bitC", bits.charAt(0));
    setBit("bitW", bits.charAt(1));
    setBit("bitN", bits.charAt(2));

    document.getElementById("velocity").innerHTML = Number(d.velocityCmPerMin).toFixed(2) + ' <span class="unit">cm/min</span>';
    document.getElementById("peak").innerHTML = Number(d.peakSurgeCmPerMin).toFixed(2) + ' <span class="unit">cm/min</span>';
    document.getElementById("peakHint").textContent = "Highest of " + d.surgeSamples + " sorted surge samples";

    etaSeconds = Number(d.overflowEtaSeconds);
    document.getElementById("eta").textContent = formatEta(etaSeconds);
    var etaHint = document.getElementById("etaHint");
    if (etaSeconds < 0) { etaHint.textContent = "Not rising: no overflow risk right now"; }
    if (etaSeconds >= 0) { etaHint.textContent = "Time until the 100 cm rim at current rate"; }

    var banner = document.getElementById("banner");
    banner.className = "banner";
    if (st === "CRITICAL") {
      banner.className = "banner show critical";
      banner.textContent = "CRITICAL: water above 80 cm. Open the flood gate now.";
    }
    if (st === "FAULT") {
      banner.className = "banner show fault";
      banner.textContent = "SENSOR FAULT: probe logic is inconsistent. Check for a broken or disconnected probe wire.";
    }

    var tbody = document.getElementById("events");
    tbody.textContent = "";
    for (var i = 0; i < d.recent.length; i++) {
      var r = d.recent[i];
      var rs = safeStatus(r.status);
      var tr = document.createElement("tr");
      tr.className = "bg-" + rs;
      var cells = [niceTime(r.timestamp), Number(r.levelCm).toFixed(1) + " cm", "[" + String(r.bits).split("").join("|") + "]", rs];
      for (var j = 0; j < cells.length; j++) {
        var td = document.createElement("td");
        td.textContent = cells[j];
        if (j === 2) { td.className = "mono"; }
        if (j === 3) { td.className = "s-" + rs; td.style.fontWeight = "700"; }
        tr.appendChild(td);
      }
      tbody.appendChild(tr);
    }
  }

  function poll() {
    fetch("/api/telemetry", { cache: "no-store" })
      .then(function (res) { if (!res.ok) { throw new Error("HTTP " + res.status); } return res.json(); })
      .then(render)
      .catch(function () { setConn("offline", "OFFLINE"); });
  }

  // Smooth local countdown between 2 s polls
  setInterval(function () {
    if (etaSeconds > 0) {
      etaSeconds = etaSeconds - 1;
      document.getElementById("eta").textContent = formatEta(etaSeconds);
    }
  }, 1000);

  poll();
  setInterval(poll, 2000);
</script>
</body>
</html>
""";
}
````

---

## 4. Build, launch and verify

### 4.1 Run it now, no hardware (simulate mode)

**Windows 11:** install **Docker Desktop** (WSL 2 backend) and start it. **Ubuntu 24.04:** `sudo apt install -y docker.io docker-compose-v2 && sudo usermod -aG docker $USER`, then log out and back in.

Run these in PowerShell (Windows) or a terminal (Ubuntu) from inside the `ligtastubig-web` folder:

```bash
# 1. Build all three images and start the containers in the background
docker compose up -d --build

# 2. All three should say "running" (java-web-app turns "healthy" after ~15 s)
docker compose ps

# 3. Watch the simulator write storm-surge readings (Ctrl+C to stop watching)
docker compose logs -f water-bridge
```

Open **http://localhost:8080**. The tank should start filling within about 20 seconds. A full storm cycle (rise to around 90 cm, drain, calm) takes about 3–4 minutes.

### 4.2 Verify each container

```bash
# water-bridge: CSV exists, 644 permissions, new rows every 2 s
docker exec water-bridge ls -l /shared
docker exec water-bridge tail -n 5 /shared/water_events.csv

# log-auditor: wait about 70 s, then check cron ran and snapshots are locked at 440
docker compose logs log-auditor
docker exec log-auditor ls -l /shared/archives
docker exec log-auditor bash -c 'wc -l /shared/water_events.csv'    # never more than 201 (header + 200)

# java-web-app: the API answers and the volume is truly read-only
curl http://localhost:8080/api/telemetry                              # Windows PowerShell: curl.exe ...
docker exec java-web-app touch /shared/hack.txt                       # expected: "Read-only file system"

# chmod 440 proof: snapshots are read-only (r--r-----)
docker exec log-auditor bash -c 'f=$(ls /shared/archives | head -1); stat -c "%A %n" /shared/archives/$f'
```

### 4.3 Run with the real hardware

1. **Upload the sketch:** Arduino IDE 2 → open `hardware/serial_bridge/serial_bridge.ino` → Board **Arduino Nano**, Processor **ATmega328P (Old Bootloader)** for most clones → Upload. Open Serial Monitor at **9600** and check for lines like `20.0,001,NORMAL`. **Close the Serial Monitor**, because only one program can use the port.
2. **Ubuntu host:**
   ```bash
   ls -l /dev/ttyUSB0                        # the Nano should appear here
   docker compose down
   docker compose -f docker-compose.yml -f docker-compose.hardware.yml up -d --build
   docker compose logs -f water-bridge       # expect: SIMULATE_MODE=false -> reading /dev/ttyUSB0
   ```
3. **Windows 11 host** (needs `usbipd-win`; run PowerShell **as Administrator**):
   ```powershell
   winget install usbipd
   usbipd list                               # find the CH340 / USB-SERIAL BUSID, e.g. 2-3
   usbipd bind --busid 2-3
   usbipd attach --wsl --busid 2-3
   docker compose down
   docker compose -f docker-compose.yml -f docker-compose.hardware.yml up -d --build
   ```
   If the container still can't see `/dev/ttyUSB0`, do the live hardware demo from Ubuntu and keep Windows for simulate mode. USB passthrough to Docker Desktop doesn't work on every setup.

### 4.4 Everyday commands

```bash
docker compose restart water-bridge          # restart one service
docker compose logs -f                       # all logs together
docker compose down                          # stop everything (data is kept)
docker compose down -v                       # stop and DELETE the tubig_data volume (fresh start)
```

### 4.5 Panel demo script (about 5 minutes)

1. Show `docker compose ps`: three containers, one shared volume.
2. Open the dashboard and let the storm rise. Point out the **[C|W|N]** bits turning on in order, the rise velocity, and the overflow countdown.
3. When it hits CRITICAL, point out the red banner, then watch the drain phase bring the countdown back to `--:--`.
4. Wait for a purple **FAULT** row (simulated broken wire), or on hardware lift the P20 wire with P50 wet. The blue LED and the dashboard both flag it.
5. Show `ls -l /shared/archives` (`-r--r-----`) and the failed `touch` on the read-only Java container.
