// Stage 5B: sends the owner's device a high-priority FCM data message so the
// owner's app starts its serving service. docs/PHASE5B_DESIGN.md Section 8.2.
// Deployed from the dashboard editor with Verify JWT off (D-071): the bearer
// is checked here against Auth. The database is reached only through the two
// service-role functions wake_claim and device_drop. Logs carry status codes
// and reason words only; never a token, a user id or a message name.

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
    console.log(`wake: oauth ${r.status}`);
    return null;
  }
  const body = await r.json();
  if (typeof body?.access_token !== "string") return null;
  cachedToken = { value: body.access_token, until: now + 50 * 60 * 1000 };
  return cachedToken.value;
}

// FCM's error code for the token, when the answer names one.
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

Deno.serve(async (req) => {
  const caller = await userIdOf(req);
  if (!caller) return json(401, { error: "unauthorized" });

  // Which platform key variables this project provides. Names, never values.
  if (req.method === "GET") {
    return json(200, { keys: { publishable: publishable.kind, secret: secret.kind } });
  }
  if (req.method !== "POST") return json(405, { error: "method" });

  let input: { target?: unknown; sid?: unknown };
  try {
    input = await req.json();
  } catch (_e) {
    return json(400, { error: "bad_request" });
  }
  const target = typeof input.target === "string" ? input.target.toLowerCase() : "";
  const sid = typeof input.sid === "string" ? input.sid.toLowerCase() : "";
  if (!UUID.test(target) || !SID.test(sid) || target === caller.toLowerCase()) {
    return json(400, { error: "bad_request" });
  }

  const claim = await rpc("wake_claim", { caller, target });
  const row = Array.isArray(claim.body) ? claim.body[0] : null;
  if (claim.status !== 200 || !row) {
    console.log(`wake: wake_claim ${claim.status}`);
    return json(502, { error: "db" });
  }
  if (row.allowed !== true) return json(429, { error: "rate_limited" }, { "retry-after": "10" });
  const token = typeof row.token === "string" ? row.token : null;
  if (!token) return json(404, { error: "no_device" });

  const projectId = Deno.env.get("FIREBASE_PROJECT_ID");
  if (!projectId) return json(503, { error: "not_configured" });
  const bearer = await accessToken();
  if (!bearer) return json(503, { error: "not_configured" });

  const r = await fetch(`https://fcm.googleapis.com/v1/projects/${projectId}/messages:send`, {
    method: "POST",
    headers: { authorization: `Bearer ${bearer}`, "content-type": "application/json" },
    body: JSON.stringify({
      message: {
        token,
        android: { priority: "high", ttl: "20s" },
        // "from" is a key FCM reserves; the ids travel as viewer and owner.
        data: { type: "wake", viewer: caller, owner: target, sid },
      },
    }),
  });
  if (r.status === 200) return json(200, { sent: true });

  let body: unknown = null;
  try {
    body = await r.json();
  } catch (_e) {
    body = null;
  }
  const code = fcmErrorCode(body);
  const detail = fcmErrorMessage(body);
  console.log(`wake: fcm ${r.status} ${code} ${detail}`);
  if (r.status === 404 && (code === "UNREGISTERED" || code === "NOT_FOUND")) {
    const drop = await rpc("device_drop", { target, token });
    if (drop.status !== 200) console.log(`wake: device_drop ${drop.status}`);
    return json(410, { error: "stale_device" });
  }
  return json(502, { error: "fcm", status: r.status, code, detail });
});
