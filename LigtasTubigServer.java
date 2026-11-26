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
