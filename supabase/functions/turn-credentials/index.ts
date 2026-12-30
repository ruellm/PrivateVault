// Stage 5B: one-hour TURN credentials for a signed-in user, for the coturn
// server of docs/PHASE5B_DESIGN.md Section 7 (use-auth-secret REST scheme).
// Deployed from the dashboard editor with Verify JWT off (D-071): the bearer
// is checked here against Auth instead. Logs carry status codes only; the
// relay host and the shared secret are function secrets and never leave it
// except as the host inside the TURN URLs.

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

const LIFETIME_S = 3600;
const STUN = "stun:stun.cloudflare.com:3478";

function json(status: number, body: unknown, extra: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json", "cache-control": "no-store", ...extra },
  });
}

// The user id behind the bearer, or null when Auth refuses it.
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

function b64(bytes: Uint8Array): string {
  let s = "";
  for (const b of bytes) s += String.fromCharCode(b);
  return btoa(s);
}

// coturn use-auth-secret: username "<expiry>:<user>", credential
// base64(HMAC-SHA1(shared secret, username)).
async function credentialFor(username: string, sharedSecret: string): Promise<string> {
  const enc = new TextEncoder();
  const key = await crypto.subtle.importKey(
    "raw",
    enc.encode(sharedSecret),
    { name: "HMAC", hash: "SHA-1" },
    false,
    ["sign"],
  );
  const mac = await crypto.subtle.sign("HMAC", key, enc.encode(username));
  return b64(new Uint8Array(mac));
}

Deno.serve(async (req) => {
  const uid = await userIdOf(req);
  if (!uid) return json(401, { error: "unauthorized" });

  // Which platform key variables this project provides. Names, never values.
  if (req.method === "GET") {
    return json(200, { keys: { publishable: publishable.kind, secret: secret.kind } });
  }
  if (req.method !== "POST") return json(405, { error: "method" });

  const host = Deno.env.get("TURN_HOST")?.trim();
  const sharedSecret = Deno.env.get("TURN_SHARED_SECRET");
  if (!host || !sharedSecret) return json(503, { error: "not_configured" });

  const expiry = Math.floor(Date.now() / 1000) + LIFETIME_S;
  const username = `${expiry}:${uid}`;
  const credential = await credentialFor(username, sharedSecret);
  return json(200, {
    iceServers: [
      { urls: [STUN] },
      {
        urls: [`turn:${host}:3478?transport=udp`, `turn:${host}:3478?transport=tcp`],
        username,
        credential,
      },
    ],
  });
});
