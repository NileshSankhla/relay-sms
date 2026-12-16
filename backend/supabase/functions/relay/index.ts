import { createRemoteJWKSet, importPKCS8, SignJWT } from "jose";
import { adminVerifier, createHandler, fcmErrorCodeOnly, isPermanentFcmTokenRejection } from "./handler.mjs";

const issuerBase = new URL(Deno.env.get("SUPABASE_URL")!);
const adminOrigin = new URL(Deno.env.get("ADMIN_ORIGIN")!);
if (issuerBase.protocol !== "https:" || adminOrigin.protocol !== "https:") {
  throw new Error("HTTPS configuration required");
}
const serviceKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
if (!serviceKey) throw new Error("Missing service configuration");
const issuer = issuerBase.origin + "/auth/v1";
const jwks = createRemoteJWKSet(new URL(issuer + "/.well-known/jwks.json"));

async function rpc(name: string, parameters: Record<string, unknown>) {
  const response = await fetch(new URL("/rest/v1/rpc/" + name, issuerBase), {
    method: "POST",
    redirect: "error",
    headers: { "Content-Type": "application/json", "apikey": serviceKey!, "Authorization": "Bearer " + serviceKey },
    body: JSON.stringify(parameters),
  });
  if (!response.ok) {
    await response.body?.cancel();
    throw new Error("Database unavailable");
  }
  return await response.json();
}
const database = {
  call: (parameters: Record<string, unknown>) => rpc("relay_access_control", parameters),
  transfer: (parameters: Record<string, unknown>) => rpc("relay_transfer", parameters),
  dropPushToken: (stale_token: string) => rpc("relay_drop_push_token", { stale_token }),
};

// Opaque wake through Firebase Cloud Messaging HTTP v1. The message carries a fixed data
// field only: no ids, no sender, no text. A push is never a trust signal. If the three
// FCM settings are absent the relay still works, but receivers only see messages when
// they next open and sync. Nothing here is logged.
const fcmProject = Deno.env.get("FCM_PROJECT_ID");
const fcmEmail = Deno.env.get("FCM_CLIENT_EMAIL");
const fcmKey = Deno.env.get("FCM_PRIVATE_KEY");
let cached: { token: string; until: number } | null = null;
async function fcmAccessToken(): Promise<string> {
  if (cached && cached.until > Date.now() + 60_000) return cached.token;
  const key = await importPKCS8(fcmKey!.replace(/\\n/g, "\n"), "RS256");
  const assertion = await new SignJWT({ scope: "https://www.googleapis.com/auth/firebase.messaging" })
    .setProtectedHeader({ alg: "RS256" })
    .setIssuer(fcmEmail!).setSubject(fcmEmail!)
    .setAudience("https://oauth2.googleapis.com/token")
    .setIssuedAt().setExpirationTime("55m").sign(key);
  const response = await fetch("https://oauth2.googleapis.com/token", {
    method: "POST", redirect: "error",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({ grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer", assertion }),
  });
  if (!response.ok) { await response.body?.cancel(); throw new Error("FCM auth unavailable"); }
  const data = await response.json();
  cached = { token: String(data.access_token), until: Date.now() + Number(data.expires_in ?? 3000) * 1000 };
  return cached.token;
}
const waker = fcmProject && fcmEmail && fcmKey ? {
  async wake(deviceToken: string) {
    const response = await fetch(`https://fcm.googleapis.com/v1/projects/${encodeURIComponent(fcmProject)}/messages:send`, {
      method: "POST", redirect: "error",
      headers: { "Content-Type": "application/json", "Authorization": "Bearer " + await fcmAccessToken() },
      body: JSON.stringify({ message: { token: deviceToken, data: { w: "1" }, android: { priority: "HIGH" } } }),
    });
    if (response.ok) {
      await response.body?.cancel();
      return { unregister: false };
    }
    const errBody = await response.json().catch(() => null);
    if (!response.bodyUsed) await response.body?.cancel().catch(() => {});
    if (isPermanentFcmTokenRejection(response.status, errBody)) {
      return { unregister: true };
    }
    const errorCode = fcmErrorCodeOnly(response.status, errBody);
    return { unregister: false, errorCode };
  },
} : null;

Deno.serve(createHandler({ database, waker, fcmConfigured: Boolean(waker), verifyAdmin: adminVerifier(jwks, issuer),
  adminOrigin: adminOrigin.origin, mount: "/relay" }));
