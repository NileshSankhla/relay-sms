import { deriveDefaultRelayUrl, normalizeRelayMountUrl } from './instance_store.js';
import { isValidHex64, validateHttpsProjectUrl } from './logic.js';
import type { DeviceRole, FirebasePublicConfig, RuntimeConfig } from './types.js';

export interface SetupBundle {
  json: string;
  uri: string;
}

function encodeUtf8Base64Url(text: string): string {
  const bytes = new TextEncoder().encode(text);
  let bin = '';
  for (let i = 0; i < bytes.length; i++) {
    bin += String.fromCharCode(bytes[i]!);
  }
  return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

export function resolveFirebaseAppIdForRole(fb: FirebasePublicConfig, role: DeviceRole): string {
  const unified = fb.appId?.trim() ?? '';
  if (unified) return unified;
  return (role === 'sender' ? fb.senderAppId : fb.receiverAppId).trim();
}

export function hasFirebaseForRole(cfg: RuntimeConfig, role: DeviceRole): boolean {
  const fb = cfg.firebase;
  if (!fb) return false;
  const appId = resolveFirebaseAppIdForRole(fb, role);
  return Boolean(
    fb.projectId.trim() &&
      /^\d{4,32}$/.test(fb.senderId.trim()) &&
      fb.apiKey.trim().length >= 16 &&
      appId.includes(':'),
  );
}

export function buildSetupBundle(
  cfg: RuntimeConfig,
  role: DeviceRole,
  inviteToken: string,
): SetupBundle | null {
  const supabaseUrl = validateHttpsProjectUrl(cfg.supabaseUrl);
  const publishableKey = cfg.publishableKey.trim();
  if (!supabaseUrl || publishableKey.length < 16) return null;
  const relayUrl = normalizeRelayMountUrl(cfg.relayUrl ?? '') ?? deriveDefaultRelayUrl(supabaseUrl);
  if (!relayUrl || !hasFirebaseForRole(cfg, role)) return null;
  const cleanInvite = inviteToken.trim().toLowerCase();
  if (!isValidHex64(cleanInvite)) return null;

  const fb = cfg.firebase!;
  const firebaseAppId = resolveFirebaseAppIdForRole(fb, role);
  const payload = {
    v: 1,
    role,
    relayUrl,
    supabaseUrl,
    supabasePublishableKey: publishableKey,
    firebaseApiKey: fb.apiKey.trim(),
    firebaseAppId,
    firebaseSenderId: fb.senderId.trim(),
    firebaseProjectId: fb.projectId.trim(),
    inviteToken: cleanInvite,
  };
  const json = JSON.stringify(payload);
  return {
    json,
    uri: `relaysms://setup#c=${encodeUtf8Base64Url(json)}`,
  };
}
