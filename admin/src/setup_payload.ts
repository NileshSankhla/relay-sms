import { deriveDefaultRelayUrl, normalizeRelayMountUrl } from './instance_store.js';
import { isValidHex64, validateHttpsProjectUrl } from './logic.js';
import type { FirebasePublicConfig, InviteRoleChoice, RuntimeConfig } from './types.js';

export type InviteBundleTokens = string | { sender: string; receiver: string };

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

export function resolveFirebaseAppIdForRole(
  fb: FirebasePublicConfig,
  role: InviteRoleChoice,
): string {
  const unified = fb.appId?.trim() ?? '';
  if (unified) return unified;
  if (role === 'both') {
    return fb.senderAppId.trim() || fb.receiverAppId.trim();
  }
  return (role === 'sender' ? fb.senderAppId : fb.receiverAppId).trim();
}

export function hasFirebaseForRole(cfg: RuntimeConfig, role: InviteRoleChoice): boolean {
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
  role: InviteRoleChoice,
  inviteOrPair: InviteBundleTokens,
): SetupBundle | null {
  const supabaseUrl = validateHttpsProjectUrl(cfg.supabaseUrl);
  const publishableKey = cfg.publishableKey.trim();
  if (!supabaseUrl || publishableKey.length < 16) return null;
  const relayUrl = normalizeRelayMountUrl(cfg.relayUrl ?? '') ?? deriveDefaultRelayUrl(supabaseUrl);
  if (!relayUrl || !hasFirebaseForRole(cfg, role)) return null;

  const fb = cfg.firebase!;
  const firebaseAppId = resolveFirebaseAppIdForRole(fb, role);
  const basePayload = {
    v: 1,
    role,
    relayUrl,
    supabaseUrl,
    supabasePublishableKey: publishableKey,
    firebaseApiKey: fb.apiKey.trim(),
    firebaseAppId,
    firebaseSenderId: fb.senderId.trim(),
    firebaseProjectId: fb.projectId.trim(),
  };

  let payload: Record<string, unknown>;
  if (role === 'both') {
    if (typeof inviteOrPair !== 'object' || inviteOrPair === null) return null;
    const senderToken =
      typeof inviteOrPair.sender === 'string' ? inviteOrPair.sender.trim().toLowerCase() : '';
    const receiverToken =
      typeof inviteOrPair.receiver === 'string' ? inviteOrPair.receiver.trim().toLowerCase() : '';
    if (
      !isValidHex64(senderToken) ||
      !isValidHex64(receiverToken) ||
      senderToken === receiverToken
    ) {
      return null;
    }
    payload = {
      ...basePayload,
      senderInviteToken: senderToken,
      receiverInviteToken: receiverToken,
    };
  } else {
    if (typeof inviteOrPair !== 'string') return null;
    const cleanInvite = inviteOrPair.trim().toLowerCase();
    if (!isValidHex64(cleanInvite)) return null;
    payload = {
      ...basePayload,
      inviteToken: cleanInvite,
    };
  }

  const json = JSON.stringify(payload);
  return {
    json,
    uri: `relaysms://setup#c=${encodeUtf8Base64Url(json)}`,
  };
}
