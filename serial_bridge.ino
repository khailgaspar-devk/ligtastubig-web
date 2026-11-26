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
