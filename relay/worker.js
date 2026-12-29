// Magic Sort Agent telemetry/command relay (Cloudflare Worker + Durable
// Object SQLite storage).
//
// App -> relay: POST /event, POST /frame (raw JPEG), GET /commands?since=,
//               POST /commands/ack
// HAL -> relay: GET /events?since=&limit=, GET /latest-frame (JPEG),
//               POST /command {type, params}
// All endpoints require Authorization: Bearer <RELAY_TOKEN> (worker secret).
//
// Storage history: originally D1 (binding DB, still bound but unused).
// Dec 28, 2026 ~21:47 PT the account exceeded D1's free-tier daily row
// read limit (5M/day): every table read 500'd until midnight UTC. The
// main burn was the retention prune on every event insert —
// DELETE ... WHERE id NOT IN (SELECT ... LIMIT 200) scans ~400 rows per
// insert, and ~11k events in the UTC day after 16:00 PT exhausted the
// quota. Storage moved to a single Durable Object's SQLite (separate
// free quota: 5M rows read/day, 100k rows written/day) and pruning is
// now a PK range delete (id <= lastId - KEEP, ~1 row). Event/command
// IDs are seeded above the last D1 id (18595) so HAL's watermark and
// the app's command cursor stay monotonic. The last <=200 D1 events
// remain in the D1 database, readable again after the quota reset, but
// are superseded by new DO events (retention is 200 anyway).
//
// Retention/privacy: last 200 events, last 1 frame, commands pruned to
// last 200. Frames only arrive while the agent runs with the game in
// foreground (enforced app-side). Command whitelist enforced here AND
// app-side; nothing here can spend coins or tap boosters/ads.

const COMMAND_WHITELIST = new Set([
  "stop", "pause", "resume", "retry-read", "set-calibration", "tap-pair",
]);
const CALIBRATION_KEYS = {
  paletteMaxScore: [30, 160],
  sampleShiftFrac: [-0.2, 0.2],
  clusterMergeScore: [15, 90],
  interTapMs: [200, 3000],
  tapDurationMs: [40, 400],
  frameEverySec: [3, 300],
};
const MAX_EVENT_BYTES = 64 * 1024;
const MAX_FRAME_BYTES = 400 * 1024;
const KEEP_EVENTS = 200;
const KEEP_COMMANDS = 200;
// Above the last D1 event id (18595, Dec 28 2026) so ids never go
// backwards across the storage migration.
const ID_SEED = 19000;

function json(obj, status = 200) {
  return new Response(JSON.stringify(obj), {
    status, headers: { "Content-Type": "application/json" },
  });
}

function authorized(req, env) {
  const header = req.headers.get("Authorization") || "";
  const token = header.startsWith("Bearer ") ? header.slice(7) : "";
  const expected = env.RELAY_TOKEN || "";
  if (!expected || token.length !== expected.length) return false;
  let diff = 0;
  for (let i = 0; i < token.length; i++) diff |= token.charCodeAt(i) ^ expected.charCodeAt(i);
  return diff === 0;
}

function validateCommand(type, params) {
  if (!COMMAND_WHITELIST.has(type)) return `command not whitelisted: ${type}`;
  if (type === "tap-pair") {
    const { from, to } = params || {};
    if (!Number.isInteger(from) || !Number.isInteger(to) ||
        from < 0 || to < 0 || from > 15 || to > 15 || from === to)
      return "tap-pair needs integer from/to in 0..15, from != to";
  }
  if (type === "set-calibration") {
    const entries = Object.entries(params || {});
    if (!entries.length) return "set-calibration needs params";
    for (const [k, v] of entries) {
      const range = CALIBRATION_KEYS[k];
      if (!range) return `unknown calibration key: ${k}`;
      if (typeof v !== "number" || v < range[0] || v > range[1])
        return `${k} out of range ${range[0]}..${range[1]}`;
    }
  }
  return null;
}

export class RelayDO {
  constructor(ctx, env) {
    this.sql = ctx.storage.sql;
    ctx.blockConcurrencyWhile(async () => {
      this.sql.exec(`CREATE TABLE IF NOT EXISTS events (
        id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL,
        type TEXT NOT NULL, payload TEXT NOT NULL)`);
      this.sql.exec(`CREATE TABLE IF NOT EXISTS commands (
        id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL,
        type TEXT NOT NULL, params TEXT NOT NULL,
        acked INTEGER NOT NULL DEFAULT 0, ack_ts INTEGER, ack_result TEXT)`);
      this.sql.exec(`CREATE TABLE IF NOT EXISTS frame (
        id INTEGER PRIMARY KEY CHECK (id = 1), ts INTEGER NOT NULL,
        reason TEXT, data TEXT NOT NULL, bytes INTEGER NOT NULL)`);
      this.sql.exec(`CREATE TABLE IF NOT EXISTS meta (
        key TEXT PRIMARY KEY, value TEXT NOT NULL)`);
      const seeded = this.sql.exec(
        "SELECT value FROM meta WHERE key = 'id_seed'").toArray();
      if (!seeded.length) {
        for (const table of ["events", "commands"]) {
          this.sql.exec("DELETE FROM sqlite_sequence WHERE name = ?", table);
          this.sql.exec(
            "INSERT INTO sqlite_sequence (name, seq) VALUES (?, ?)",
            table, ID_SEED);
        }
        this.sql.exec(
          "INSERT INTO meta (key, value) VALUES ('id_seed', ?)",
          String(ID_SEED));
      }
    });
  }

  one(query, ...binds) {
    return this.sql.exec(query, ...binds).toArray()[0] || null;
  }

  lastInsertId() {
    return this.one("SELECT last_insert_rowid() AS id").id;
  }

  async fetch(req) {
    const url = new URL(req.url);
    const path = url.pathname;
    const now = Date.now();
    try {
      if (req.method === "GET" && path === "/health") {
        // Contiguous ids (range prune) => count from PK endpoints,
        // no COUNT(*) scan.
        const agg = this.one(
          "SELECT MIN(id) AS lo, MAX(id) AS hi FROM events");
        const events = agg && agg.hi !== null ? agg.hi - agg.lo + 1 : 0;
        const fr = this.one("SELECT ts, reason, bytes FROM frame WHERE id=1");
        return json({ ok: true, service: "magic-sort-relay", events,
                      lastId: agg?.hi ?? ID_SEED, frame: fr || null, now });
      }

      if (req.method === "POST" && path === "/event") {
        const text = await req.text();
        if (text.length > MAX_EVENT_BYTES) return json({ ok: false, error: "event too large" }, 413);
        let obj; try { obj = JSON.parse(text); } catch { return json({ ok: false, error: "bad json" }, 400); }
        const type = String(obj.type || "log").slice(0, 40);
        this.sql.exec(
          "INSERT INTO events (ts, type, payload) VALUES (?, ?, ?)",
          now, type, text);
        const id = this.lastInsertId();
        // PK range prune: deletes ~1 row, reads ~1 row. (The old
        // NOT IN (SELECT ... LIMIT 200) form scanned ~400 rows per
        // insert and exhausted D1's free daily row-read quota.)
        this.sql.exec("DELETE FROM events WHERE id <= ?", id - KEEP_EVENTS);
        return json({ ok: true, id });
      }

      if (req.method === "GET" && path === "/status") {
        const last = this.one(
          "SELECT id, ts, type, payload FROM events ORDER BY id DESC LIMIT 1");
        const fr = this.one("SELECT ts, reason, bytes FROM frame WHERE id=1");
        const cmd = this.one(
          "SELECT id, type, acked, ack_result FROM commands ORDER BY id DESC LIMIT 1");
        let lastPayload = null;
        try { lastPayload = last ? JSON.parse(last.payload) : null; } catch { /* ignore */ }
        return json({ ok: true, now,
          lastEvent: last ? { id: last.id, ts: last.ts, type: last.type,
                              message: lastPayload?.message || "" } : null,
          frame: fr || null, lastCommand: cmd || null });
      }

      if (req.method === "GET" && path === "/events") {
        const since = parseInt(url.searchParams.get("since") || "0", 10) || 0;
        const limit = Math.min(200, parseInt(url.searchParams.get("limit") || "50", 10) || 50);
        // Long-poll: ?wait=<seconds, max 25> blocks until new events exist.
        const waitSec = Math.min(25, Math.max(0,
          parseInt(url.searchParams.get("wait") || "0", 10) || 0));
        const deadline = Date.now() + waitSec * 1000;
        let rows;
        for (;;) {
          rows = this.sql.exec(
            "SELECT id, ts, type, payload FROM events WHERE id > ? ORDER BY id ASC LIMIT ?",
            since, limit).toArray();
          if (rows.length > 0 || Date.now() >= deadline) break;
          await new Promise((r) => setTimeout(r, 1000));
        }
        const events = rows.map((row) => {
          let payload = null;
          try { payload = JSON.parse(row.payload); } catch { /* keep null */ }
          return { id: row.id, ts: row.ts, type: row.type, payload };
        });
        const lastId = events.length ? events[events.length - 1].id : since;
        const etag = `"ev-${lastId}-${events.length}"`;
        if (req.headers.get("If-None-Match") === etag && waitSec === 0) {
          return new Response(null, { status: 304, headers: { ETag: etag } });
        }
        return new Response(JSON.stringify({ ok: true, events, lastId }), {
          headers: { "Content-Type": "application/json", ETag: etag },
        });
      }

      if (req.method === "POST" && path === "/frame") {
        const buf = await req.arrayBuffer();
        if (buf.byteLength === 0) return json({ ok: false, error: "empty frame" }, 400);
        if (buf.byteLength > MAX_FRAME_BYTES)
          return json({ ok: false, error: "frame too large" }, 413);
        const bytes = new Uint8Array(buf);
        let binary = "";
        for (let i = 0; i < bytes.length; i += 0x8000)
          binary += String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000));
        const b64 = btoa(binary);
        const reason = (req.headers.get("X-Frame-Reason") || "").slice(0, 80);
        this.sql.exec(
          `INSERT INTO frame (id, ts, reason, data, bytes) VALUES (1, ?, ?, ?, ?)
           ON CONFLICT(id) DO UPDATE SET ts=excluded.ts, reason=excluded.reason,
             data=excluded.data, bytes=excluded.bytes`,
          now, reason, b64, buf.byteLength);
        return json({ ok: true, bytes: buf.byteLength, ts: now });
      }

      if (req.method === "GET" && path === "/latest-frame") {
        const fr = this.one(
          "SELECT ts, reason, data, bytes FROM frame WHERE id=1");
        if (!fr) return json({ ok: false, error: "no frame yet" }, 404);
        if (url.searchParams.get("format") === "json") {
          return json({ ok: true, ts: fr.ts, reason: fr.reason,
                        bytes: fr.bytes, jpegBase64: fr.data });
        }
        const binary = atob(fr.data);
        const bytes = new Uint8Array(binary.length);
        for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
        return new Response(bytes, { headers: {
          "Content-Type": "image/jpeg",
          "X-Frame-Ts": String(fr.ts),
          "X-Frame-Reason": fr.reason || "",
        }});
      }

      if (req.method === "POST" && path === "/command") {
        let obj; try { obj = await req.json(); } catch { return json({ ok: false, error: "bad json" }, 400); }
        const type = String(obj.type || "");
        const params = obj.params || {};
        const err = validateCommand(type, params);
        if (err) return json({ ok: false, error: err }, 400);
        this.sql.exec(
          "INSERT INTO commands (ts, type, params) VALUES (?, ?, ?)",
          now, type, JSON.stringify(params));
        const id = this.lastInsertId();
        this.sql.exec(
          "DELETE FROM commands WHERE id <= ?", id - KEEP_COMMANDS);
        return json({ ok: true, id, type });
      }

      if (req.method === "GET" && path === "/commands") {
        const since = parseInt(url.searchParams.get("since") || "0", 10) || 0;
        const rows = this.sql.exec(
          "SELECT id, ts, type, params FROM commands WHERE id > ? AND acked = 0 ORDER BY id ASC LIMIT 20",
          since).toArray();
        const commands = rows.map((row) => ({
          id: row.id, ts: row.ts, type: row.type,
          params: JSON.parse(row.params || "{}"),
        }));
        return json({ ok: true, commands });
      }

      if (req.method === "POST" && path === "/commands/ack") {
        let obj; try { obj = await req.json(); } catch { return json({ ok: false, error: "bad json" }, 400); }
        this.sql.exec(
          "UPDATE commands SET acked=1, ack_ts=?, ack_result=? WHERE id=?",
          now, String(obj.result || "").slice(0, 500), obj.id);
        return json({ ok: true });
      }

      return json({ ok: false, error: "not found" }, 404);
    } catch (e) {
      return json({ ok: false, error: String(e && e.message || e) }, 500);
    }
  }
}

export default {
  async fetch(req, env) {
    if (!authorized(req, env)) return json({ ok: false, error: "unauthorized" }, 401);
    const stub = env.RELAY_DO.get(env.RELAY_DO.idFromName("relay"));
    return stub.fetch(req);
  },
};
