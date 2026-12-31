// Stage 5C1: records a request to view a shared photo and pushes the owner's
// device; also the second push, the retry, the cancel and the new-share
// push. docs/PHASE5C1_DESIGN.md Section 6. Replaces wake (P5C-22).
// Deployed from the dashboard editor with Verify JWT off (D-071): the bearer
// is checked here against Auth. The database is reached only through the
// service-role claim functions of 0004_sharing.sql. Logs carry the action,
// status codes and reason words only; never a token, a user id, a handle or
// a signature.

type KeyKind = "new" | "legacy" | "none";

// The platform gives SUPABASE_PUBLISHABLE_KEYS and SUPABASE_SECRET_KEYS as
// JSON keyed by key name, the first key under "default", beside the legacy
// SUPABASE_ANON_KEY and SUPABASE_SERVICE_ROLE_KEY. New first, legacy after.
function keyFrom(jsonName: string, legacyName: string): { key: string | null; kind: KeyKind } {
  const json = Deno.env.get(jsonName);
  if (json) {
    try {
      const parsed = JSON.parse(json);
      const candidate = Array.isArray(parsed)
        ? parsed[0]
        : (parsed?.default ?? Object.values(parsed ?? {})[0]);
      const key = typeof candidate === "string" ? candidate : candidate?.key ?? candidate?.api_key;
      if (typeof key === "string" && key.length > 0) return { key, kind: "new" };
    } catch (_e) {
      // fall through to the legacy name
    }
  }
  const legacy = Deno.env.get(legacyName);
  if (legacy) return { key: legacy, kind: "legacy" };
  return { key: null, kind: "none" };
}

const publishable = keyFrom("SUPABASE_PUBLISHABLE_KEYS", "SUPABASE_ANON_KEY");
const secret = keyFrom("SUPABASE_SECRET_KEYS", "SUPABASE_SERVICE_ROLE_KEY");
const supabaseUrl = (Deno.env.get("SUPABASE_URL") ?? "").replace(/\/$/, "");

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const SID = /^[0-9a-f]{32}$/i;
// 64 bytes of standard base64: 86 characters and two padding signs.
const SIG = /^[A-Za-z0-9+/]{86}==$/;

function json(status: number, body: unknown, extra: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json", "cache-control": "no-store", ...extra },
  });
}

async function userIdOf(req: Request): Promise<string | null> {
  const auth = req.headers.get("authorization") ?? "";
  if (!auth.toLowerCase().startsWith("bearer ") || !publishable.key) return null;
  const r = await fetch(`${supabaseUrl}/auth/v1/user`, {
    headers: { authorization: auth, apikey: publishable.key },
  });
  if (r.status !== 200) return null;
  const user = await r.json();
  return typeof user?.id === "string" ? user.id : null;
}

// A PostgREST rpc call as the service role. The secret key goes in apikey;
// both the new secret key and the legacy service-role JWT work that way.
async function rpc(name: string, args: Record<string, unknown>): Promise<{ status: number; body: unknown }> {
  if (!secret.key) return { status: 0, body: null };
  const r = await fetch(`${supabaseUrl}/rest/v1/rpc/${name}`, {
    method: "POST",
    headers: { apikey: secret.key, authorization: `Bearer ${secret.key}`, "content-type": "application/json" },
    body: JSON.stringify(args),
  });
  let body: unknown = null;
  try {
    body = await r.json();
  } catch (_e) {
    body = null;
  }
  return { status: r.status, body };
}

// The claim functions return one row; this takes it or null.
type Claim = Record<string, unknown>;
async function claim(name: string, args: Record<string, unknown>): Promise<Claim | null> {
  const r = await rpc(name, args);
  const row = Array.isArray(r.body) ? r.body[0] : null;
  if (r.status !== 200 || !row || typeof row !== "object") {
    console.log(`request-view: ${name} ${r.status}`);
    return null;
  }
  return row as Claim;
}

// Service account access token for FCM, cached for 50 minutes.
let cachedToken: { value: string; until: number } | null = null;

function b64url(bytes: Uint8Array): string {
  let s = "";
  for (const b of bytes) s += String.fromCharCode(b);
  return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function pemToDer(pem: string): Uint8Array {
  const body = pem.replace(/\\n/g, "\n").replace(/-----[A-Z ]+-----/g, "").replace(/\s+/g, "");
  const bin = atob(body);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

async function accessToken(): Promise<string | null> {
  const now = Date.now();
  if (cachedToken && cachedToken.until > now) return cachedToken.value;
  const email = Deno.env.get("FIREBASE_CLIENT_EMAIL");
  const pem = Deno.env.get("FIREBASE_PRIVATE_KEY");
  if (!email || !pem) return null;
  const key = await crypto.subtle.importKey(
    "pkcs8",
    pemToDer(pem).buffer as ArrayBuffer,
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
    false,
    ["sign"],
  );
  const iat = Math.floor(now / 1000);
  const enc = new TextEncoder();
  const header = b64url(enc.encode(JSON.stringify({ alg: "RS256", typ: "JWT" })));
  const claims = b64url(enc.encode(JSON.stringify({
    iss: email,
    scope: "https://www.googleapis.com/auth/firebase.messaging",
    aud: "https://oauth2.googleapis.com/token",
    iat,
    exp: iat + 3600,
  })));
  const signature = new Uint8Array(await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key, enc.encode(`${header}.${claims}`)));
  const assertion = `${header}.${claims}.${b64url(signature)}`;
  const r = await fetch("https://oauth2.googleapis.com/token", {
    method: "POST",
    headers: { "content-type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({ grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer", assertion }),
  });
  if (r.status !== 200) {
    console.log(`request-view: oauth ${r.status}`);
    return null;
  }
  const body = await r.json();
  if (typeof body?.access_token !== "string") return null;
  cachedToken = { value: body.access_token, until: now + 50 * 60 * 1000 };
  return cachedToken.value;
}

// FCM's own sentence for the error, for the log and the 502 body. It names
// the field or the token state, never the token.
function fcmErrorMessage(body: unknown): string {
  if (!body || typeof body !== "object") return "";
  const err = (body as { error?: { message?: unknown } }).error;
  const m = err && typeof err.message === "string" ? err.message : "";
  return m.slice(0, 160);
}

function fcmErrorCode(body: unknown): string {
  const err = (body as { error?: { status?: string; details?: Record<string, unknown>[] } })?.error;
  for (const d of err?.details ?? []) {
    if (typeof d.errorCode === "string") return d.errorCode;
  }
  return typeof err?.status === "string" ? err.status : "";
}

type Push = { priority: "high" | "normal"; ttl: string; data: Record<string, string> };

// One data-only message to one device. Returns the response to send, or
// null when the push went out. target is the user whose device row is
// dropped when FCM reports the token unregistered. extra is added to every
// error body, so an action whose row is already written can name it.
// Anything thrown on the way (network, key import) becomes a 502.
async function push(target: string, token: string, p: Push, extra: Record<string, unknown> = {}): Promise<Response | null> {
  try {
    return await pushOnce(target, token, p, extra);
  } catch (e) {
    console.log(`request-view: push threw ${e instanceof Error ? e.name : "error"}`);
    return json(502, { error: "push", ...extra });
  }
}

async function pushOnce(target: string, token: string, p: Push, extra: Record<string, unknown>): Promise<Response | null> {
  const projectId = Deno.env.get("FIREBASE_PROJECT_ID");
  if (!projectId) return json(503, { error: "not_configured", ...extra });
  const bearer = await accessToken();
  if (!bearer) return json(503, { error: "not_configured", ...extra });

  const r = await fetch(`https://fcm.googleapis.com/v1/projects/${projectId}/messages:send`, {
    method: "POST",
    headers: { authorization: `Bearer ${bearer}`, "content-type": "application/json" },
    body: JSON.stringify({
      message: {
        token,
        android: { priority: p.priority, ttl: p.ttl },
        data: p.data,
      },
    }),
  });
  if (r.status === 200) return null;

  let body: unknown = null;
  try {
    body = await r.json();
  } catch (_e) {
    body = null;
  }
  const code = fcmErrorCode(body);
  const detail = fcmErrorMessage(body);
  console.log(`request-view: fcm ${r.status} ${code} ${detail}`);
  if (r.status === 404 && (code === "UNREGISTERED" || code === "NOT_FOUND")) {
    const drop = await rpc("device_drop", { target, token });
    if (drop.status !== 200) console.log(`request-view: device_drop ${drop.status}`);
    return json(410, { error: "stale_device", ...extra });
  }
  return json(502, { error: "fcm", status: r.status, code, detail, ...extra });
}

// A request waits 5 minutes for the owner, so its pushes may arrive that
// late; the owner's app drops a duplicate or a request no longer pending. A
// retry is useful for seconds only.
const TTL_REQUEST = "300s";
const TTL_RETRY = "20s";
const TTL_LONG = "3600s";

function str(x: unknown): string {
  return typeof x === "string" ? x : "";
}

// HTTP status for a claim status word that is not ok.
const REFUSALS: Record<string, number> = {
  no_share: 404,
  not_recipient: 403,
  not_requester: 403,
  not_owner: 403,
  not_accepted: 403,
  revoked: 403,
  too_soon: 429,
  not_pending: 409,
  delivered: 409,
  already: 409,
  expired: 409,
  attempts: 409,
  not_allowed: 409,
};

Deno.serve(async (req) => {
  const caller = await userIdOf(req);
  if (!caller) return json(401, { error: "unauthorized" });

  // Which platform key variables this project provides. Names, never values.
  if (req.method === "GET") {
    return json(200, { keys: { publishable: publishable.kind, secret: secret.kind } });
  }
  if (req.method !== "POST") return json(405, { error: "method" });

  let input: Record<string, unknown>;
  try {
    input = await req.json();
  } catch (_e) {
    return json(400, { error: "bad_request" });
  }
  if (!input || typeof input !== "object") return json(400, { error: "bad_request" });
  const action = str(input.action);
  const share = str(input.share).toLowerCase();
  const request = str(input.request).toLowerCase();
  const sid = str(input.sid).toLowerCase();
  const sig = str(input.sig);
  const ts = typeof input.ts === "number" && Number.isFinite(input.ts) ? Math.floor(input.ts) : NaN;

  // The row the action acts on and the push it sends. Each branch validates
  // its own fields; anything else is 400.
  if (action === "request") {
    if (!UUID.test(share) || !SID.test(sid) || !SIG.test(sig) || !Number.isFinite(ts) || ts < 0) {
      return json(400, { error: "bad_request" });
    }
    const row = await claim("request_claim", { share, caller, ts, sig, sid });
    if (!row) return json(502, { error: "db" });
    const status = str(row.status);
    const id = str(row.request);
    const owner = str(row.owner);
    console.log(`request-view: request ${status}`);
    if (status === "too_soon") return json(429, { error: "too_soon" }, { "retry-after": "60" });
    if (status === "revoked") return json(403, { error: "revoked", request: id });
    if (status !== "ok") return json(REFUSALS[status] ?? 409, { error: status });
    const token = str(row.token);
    if (!token) return json(404, { error: "no_device", request: id });
    // The row stands from here on: every answer names it.
    const failed = await push(owner, token, {
      priority: "high",
      ttl: TTL_REQUEST,
      data: { type: "view_request", request: id, share, requester: caller, owner, sid },
    }, { request: id });
    return failed ?? json(200, { request: id });
  }

  if (action === "repush") {
    if (!UUID.test(request)) return json(400, { error: "bad_request" });
    const row = await claim("repush_claim", { request, caller });
    if (!row) return json(502, { error: "db" });
    const status = str(row.status);
    const owner = str(row.owner);
    console.log(`request-view: repush ${status}`);
    if (status !== "ok") return json(REFUSALS[status] ?? 409, { error: status });
    const token = str(row.token);
    if (!token) return json(404, { error: "no_device" });
    const failed = await push(owner, token, {
      priority: "high",
      ttl: TTL_REQUEST,
      data: { type: "view_request", request, share: str(row.share), requester: caller, owner, sid: str(row.sid) },
    });
    return failed ?? json(200, { sent: true });
  }

  if (action === "retry") {
    if (!UUID.test(request) || !SID.test(sid)) return json(400, { error: "bad_request" });
    const row = await claim("retry_claim", { request, caller, sid });
    if (!row) return json(502, { error: "db" });
    const status = str(row.status);
    const owner = str(row.owner);
    console.log(`request-view: retry ${status}`);
    if (status !== "ok") return json(REFUSALS[status] ?? 409, { error: status });
    const token = str(row.token);
    if (!token) return json(404, { error: "no_device" });
    // No share id here: the owner's app finds the live session by request id.
    const failed = await push(owner, token, {
      priority: "high",
      ttl: TTL_RETRY,
      data: { type: "view_retry", request, requester: caller, owner, sid },
    });
    return failed ?? json(200, { sent: true });
  }

  if (action === "cancel") {
    if (!UUID.test(request)) return json(400, { error: "bad_request" });
    const row = await claim("cancel_claim", { request, caller });
    if (!row) return json(502, { error: "db" });
    const status = str(row.status);
    const owner = str(row.owner);
    console.log(`request-view: cancel ${status}`);
    if (status === "not_requester") return json(403, { error: status });
    // not_pending is still a 200: the request is over either way.
    const token = str(row.token);
    if (status === "cancelled" && token) {
      const failed = await push(owner, token, {
        priority: "normal",
        ttl: TTL_LONG,
        data: { type: "request_cancelled", request, owner },
      });
      if (failed && failed.status !== 410) return failed;
    }
    return json(200, { status });
  }

  if (action === "shared") {
    if (!UUID.test(share)) return json(400, { error: "bad_request" });
    const row = await claim("shared_claim", { share, caller });
    if (!row) return json(502, { error: "db" });
    const status = str(row.status);
    const recipient = str(row.recipient);
    console.log(`request-view: shared ${status}`);
    if (status !== "ok") return json(REFUSALS[status] ?? 409, { error: status });
    const token = str(row.token);
    if (!token) return json(404, { error: "no_device" });
    const failed = await push(recipient, token, {
      priority: "high",
      ttl: TTL_LONG,
      data: { type: "new_share", recipient },
    });
    return failed ?? json(200, { sent: true });
  }

  return json(400, { error: "bad_request" });
});
