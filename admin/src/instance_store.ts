import { validateHttpsProjectUrl } from './logic.js';
import type { FirebasePublicConfig, RuntimeConfig } from './types.js';

export const INSTANCE_STORAGE_KEY = 'relaysms.v2.instance_config';

const FORBIDDEN_SECRET_KEYS = [
  'secret',
  'sb_secret',
  'service_role',
  'password',
  'refresh_token',
  'access_token',
  'private_key',
  'invite',
];

function stripTrailingSlash(url: string): string {
  return url.trim().replace(/\/+$/, '');
}

export function normalizeRelayMountUrl(raw: string): string | null {
  try {
    const u = new URL(raw.trim());
    if (u.protocol !== 'https:' || !u.hostname) return null;
    if (u.search || u.hash || u.username || u.password) return null;
    const pathName = !u.pathname || u.pathname === '/' ? '/functions/v1/relay/' : u.pathname.endsWith('/') ? u.pathname : `${u.pathname}/`;
    return `${u.origin}${pathName}`;
  } catch {
    return null;
  }
}

export function deriveDefaultRelayUrl(supabaseOrigin: string): string {
  const valid = validateHttpsProjectUrl(supabaseOrigin);
  return valid ? `${valid}/functions/v1/relay/` : '';
}

function containsForbiddenSecretPattern(value: string): boolean {
  const lower = value.toLowerCase();
  return lower.includes('sb_secret_') || lower.includes('-----begin private key-----');
}

function sanitizeFirebase(raw: unknown): FirebasePublicConfig | undefined {
  if (!raw || typeof raw !== 'object') return undefined;
  const rec = raw as Record<string, unknown>;
  const projectId = typeof rec.projectId === 'string' ? rec.projectId.trim() : '';
  const senderId = typeof rec.senderId === 'string' ? rec.senderId.trim() : '';
  const apiKey = typeof rec.apiKey === 'string' ? rec.apiKey.trim() : '';
  const senderAppId = typeof rec.senderAppId === 'string' ? rec.senderAppId.trim() : '';
  const receiverAppId = typeof rec.receiverAppId === 'string' ? rec.receiverAppId.trim() : '';
  if ([projectId, senderId, apiKey, senderAppId, receiverAppId].some(containsForbiddenSecretPattern)) {
    return undefined;
  }
  if (!projectId && !senderId && !apiKey && !senderAppId && !receiverAppId) return undefined;
  return { projectId, senderId, apiKey, senderAppId, receiverAppId };
}

export function sanitizePublicRuntimeConfig(raw: unknown): RuntimeConfig | null {
  if (!raw || typeof raw !== 'object') return null;
  const rec = raw as Record<string, unknown>;
  for (const key of Object.keys(rec)) {
    const lowerKey = key.toLowerCase();
    if (FORBIDDEN_SECRET_KEYS.some((bad) => lowerKey.includes(bad))) {
      return null;
    }
  }
  const supabaseRaw = typeof rec.supabaseUrl === 'string' ? rec.supabaseUrl : '';
  const supabaseUrl = validateHttpsProjectUrl(supabaseRaw) ?? '';
  const publishableKey = typeof rec.publishableKey === 'string' ? rec.publishableKey.trim() : '';
  if (containsForbiddenSecretPattern(publishableKey)) return null;

  const relayRaw = typeof rec.relayUrl === 'string' ? rec.relayUrl.trim() : '';
  const relayUrl = relayRaw ? normalizeRelayMountUrl(relayRaw) ?? '' : '';
  const firebase = sanitizeFirebase(rec.firebase);

  const out: RuntimeConfig = { supabaseUrl, publishableKey };
  if (relayUrl) out.relayUrl = relayUrl;
  else if (supabaseUrl) out.relayUrl = deriveDefaultRelayUrl(supabaseUrl);
  if (firebase) out.firebase = firebase;
  return out;
}

export function loadSavedPublicConfig(storage: Storage | null | undefined = safeLocalStorage()): RuntimeConfig | null {
  if (!storage) return null;
  try {
    const raw = storage.getItem(INSTANCE_STORAGE_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as unknown;
    return sanitizePublicRuntimeConfig(parsed);
  } catch {
    return null;
  }
}

export function savePublicConfig(cfg: RuntimeConfig, storage: Storage | null | undefined = safeLocalStorage()): void {
  if (!storage) return;
  const sanitized = sanitizePublicRuntimeConfig(cfg);
  if (!sanitized) return;
  try {
    storage.setItem(INSTANCE_STORAGE_KEY, JSON.stringify(sanitized));
  } catch {
    // Best-effort non-secret preference persistence only.
  }
}

export function clearSavedPublicConfig(storage: Storage | null | undefined = safeLocalStorage()): void {
  if (!storage) return;
  try {
    storage.removeItem(INSTANCE_STORAGE_KEY);
  } catch {
    // Ignore storage removal errors in restricted frames.
  }
}

function decodeBase64UrlUtf8(b64u: string): string {
  const norm = b64u.replace(/-/g, '+').replace(/_/g, '/');
  const padded = norm + '='.repeat((4 - (norm.length % 4)) % 4);
  const bin = atob(padded);
  const bytes = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
  return new TextDecoder('utf-8', { fatal: true }).decode(bytes);
}

export function parseConfigFromUrlHash(hash: string): Partial<RuntimeConfig> | null {
  if (!hash || !hash.startsWith('#') || hash.length <= 1) return null;
  const raw = hash.slice(1);
  const params = new URLSearchParams(raw);
  for (const key of params.keys()) {
    const lk = key.toLowerCase();
    if (FORBIDDEN_SECRET_KEYS.some((bad) => lk.includes(bad))) {
      return null;
    }
  }

  const encoded = params.get('c') ?? params.get('config');
  if (encoded) {
    try {
      const jsonObj = JSON.parse(decodeBase64UrlUtf8(encoded)) as unknown;
      return sanitizePublicRuntimeConfig(jsonObj);
    } catch {
      return null;
    }
  }

  const candidate: Record<string, unknown> = {
    supabaseUrl: stripTrailingSlash(params.get('supabaseUrl') ?? params.get('url') ?? ''),
    publishableKey: (params.get('publishableKey') ?? params.get('key') ?? '').trim(),
  };
  const relayUrl = params.get('relayUrl');
  if (relayUrl) candidate.relayUrl = relayUrl;

  const projectId = params.get('firebaseProjectId') ?? params.get('projectId') ?? '';
  const senderId = params.get('firebaseSenderId') ?? params.get('senderId') ?? '';
  const apiKey = params.get('firebaseApiKey') ?? params.get('apiKey') ?? '';
  const senderAppId = params.get('firebaseSenderAppId') ?? params.get('senderAppId') ?? '';
  const receiverAppId = params.get('firebaseReceiverAppId') ?? params.get('receiverAppId') ?? '';
  if (projectId || senderId || apiKey || senderAppId || receiverAppId) {
    candidate.firebase = { projectId, senderId, apiKey, senderAppId, receiverAppId };
  }
  const clean = sanitizePublicRuntimeConfig(candidate);
  if (!clean) return null;
  if (!clean.supabaseUrl && !clean.publishableKey && !clean.firebase) return null;
  return clean;
}

export function scrubUrlFragment(): void {
  try {
    if (typeof window !== 'undefined' && window.location.hash && typeof window.history?.replaceState === 'function') {
      window.history.replaceState(null, '', window.location.pathname + window.location.search);
    }
  } catch {
    // Ignore history API errors.
  }
}

export function mergeRuntimeConfigs(base: RuntimeConfig, incoming: Partial<RuntimeConfig>): RuntimeConfig {
  const supabaseUrl = incoming.supabaseUrl || base.supabaseUrl;
  const publishableKey = incoming.publishableKey || base.publishableKey;
  const relayUrl = incoming.relayUrl || base.relayUrl || deriveDefaultRelayUrl(supabaseUrl);
  const baseFb = base.firebase ?? { projectId: '', senderId: '', apiKey: '', senderAppId: '', receiverAppId: '' };
  const incFb = incoming.firebase;
  const firebase = incFb
    ? {
        projectId: incFb.projectId || baseFb.projectId,
        senderId: incFb.senderId || baseFb.senderId,
        apiKey: incFb.apiKey || baseFb.apiKey,
        senderAppId: incFb.senderAppId || baseFb.senderAppId,
        receiverAppId: incFb.receiverAppId || baseFb.receiverAppId,
      }
    : base.firebase;

  const out: RuntimeConfig = { supabaseUrl, publishableKey };
  if (relayUrl) out.relayUrl = relayUrl;
  if (firebase && (firebase.projectId || firebase.senderId || firebase.apiKey || firebase.senderAppId || firebase.receiverAppId)) {
    out.firebase = firebase;
  }
  return out;
}

export function parseGoogleServicesJson(rawText: string, existing?: FirebasePublicConfig): FirebasePublicConfig {
  const parsed = JSON.parse(rawText) as {
    project_info?: { project_id?: string; project_number?: string };
    client?: Array<{
      client_info?: { mobilesdk_app_id?: string; android_client_info?: { package_name?: string } };
      api_key?: Array<{ current_key?: string }>;
    }>;
  };
  if (!parsed || typeof parsed !== 'object' || !parsed.project_info || !Array.isArray(parsed.client)) {
    throw new Error('Invalid google-services.json structure');
  }
  const projectId = (parsed.project_info.project_id ?? existing?.projectId ?? '').trim();
  const senderId = (parsed.project_info.project_number ?? existing?.senderId ?? '').trim();
  let apiKey = (existing?.apiKey ?? '').trim();
  let senderAppId = (existing?.senderAppId ?? '').trim();
  let receiverAppId = (existing?.receiverAppId ?? '').trim();

  for (const client of parsed.client) {
    const pkg = client?.client_info?.android_client_info?.package_name?.trim();
    const appId = client?.client_info?.mobilesdk_app_id?.trim() ?? '';
    const key = client?.api_key?.[0]?.current_key?.trim() ?? '';
    if (key && !apiKey) apiKey = key;
    if (pkg === 'in.relaysms.v2.sender' && appId) {
      senderAppId = appId;
      if (key) apiKey = key;
    } else if (pkg === 'in.relaysms.v2.receiver' && appId) {
      receiverAppId = appId;
      if (key) apiKey = key;
    }
  }
  if (!projectId || !senderId || !apiKey) {
    throw new Error('google-services.json missing project_id, project_number, or api_key');
  }
  return { projectId, senderId, apiKey, senderAppId, receiverAppId };
}

function safeLocalStorage(): Storage | null {
  try {
    return typeof window !== 'undefined' && window.localStorage ? window.localStorage : null;
  } catch {
    return null;
  }
}
