import { STRINGS } from './strings.js';
import type {
  DeviceLifecycleKind,
  FirebasePublicConfig,
  Installation,
  InviteRoleChoice,
  InviteTtlPreset,
  Route,
  RouteStatusKind,
  RuntimeConfig,
  WizardDraftConfig,
} from './types.js';

const HEX_32_RE = /^[0-9a-f]{32}$/;
const HEX_64_RE = /^[0-9a-f]{64}$/;
const TOTP_CODE_RE = /^\d{6}$/;
const SUPABASE_REF_RE = /^[a-z0-9]{20}$/;

export const INVITE_TTL_PRESETS: readonly InviteTtlPreset[] = [
  { id: '1h', minutes: 60, label: STRINGS.invites.preset1h },
  { id: '24h', minutes: 1440, label: STRINGS.invites.preset24h },
  { id: '7d', minutes: 10080, label: STRINGS.invites.preset7d },
  { id: '30d', minutes: 43200, label: STRINGS.invites.preset30d },
  { id: 'never', minutes: 0, label: STRINGS.invites.presetNever },
];

export const DEFAULT_INVITE_TTL_MINUTES = 10080;

export function isValidHex32(value: string): boolean {
  return HEX_32_RE.test(value);
}

export function isValidHex64(value: string): boolean {
  return HEX_64_RE.test(value);
}

export function isValidTotpCode(code: string): boolean {
  return TOTP_CODE_RE.test(code.trim());
}

export function validateHttpsProjectUrl(raw: string): string | null {
  try {
    const u = new URL(raw.trim());
    if (u.protocol !== 'https:' || !u.hostname) return null;
    if (u.search || u.hash || u.username || u.password) return null;
    return u.origin;
  } catch {
    return null;
  }
}

export function normalizeRelayMountUrl(raw: string): string | null {
  try {
    const u = new URL(raw.trim());
    if (u.protocol !== 'https:' || !u.hostname) return null;
    if (u.search || u.hash || u.username || u.password) return null;
    const pathName =
      !u.pathname || u.pathname === '/'
        ? '/functions/v1/relay/'
        : u.pathname.endsWith('/')
          ? u.pathname
          : `${u.pathname}/`;
    return `${u.origin}${pathName}`;
  } catch {
    return null;
  }
}

export function deriveDefaultRelayUrl(supabaseOrigin: string): string {
  const valid = validateHttpsProjectUrl(supabaseOrigin);
  return valid ? `${valid}/functions/v1/relay/` : '';
}

export function containsForbiddenSecretPattern(value: string): boolean {
  const lower = value.toLowerCase();
  return (
    lower.includes('sb_secret_') ||
    lower.includes('-----begin private key-----') ||
    lower.includes('-----begin rsa private key-----')
  );
}

export function validatePublishableKeyInput(
  rawKey: string,
): { ok: true; key: string } | { ok: false; reason: 'empty' | 'secret'; error: string } {
  const key = rawKey.trim();
  if (!key) {
    return { ok: false, reason: 'empty', error: STRINGS.wizard.step1KeyEmpty };
  }
  if (containsForbiddenSecretPattern(key)) {
    return { ok: false, reason: 'secret', error: STRINGS.config.secretKeyRejectedError };
  }
  return { ok: true, key };
}

export function resolveInitialRelayOverride(supabaseUrl: string, relayUrl?: string): string {
  const trimmed = (relayUrl ?? '').trim();
  if (!trimmed) return '';
  const derived = deriveDefaultRelayUrl(supabaseUrl);
  const normalized = normalizeRelayMountUrl(trimmed);
  if (derived && normalized === derived) return '';
  return normalized ?? trimmed;
}

export function syncRelayOverrideOnUrlChange(
  prevSupabaseUrl: string,
  nextSupabaseUrl: string,
  currentRelayOverride: string,
): string {
  const trimmed = currentRelayOverride.trim();
  if (!trimmed) return '';
  const prevDerived = deriveDefaultRelayUrl(prevSupabaseUrl);
  const nextDerived = deriveDefaultRelayUrl(nextSupabaseUrl);
  const normalizedOverride = normalizeRelayMountUrl(trimmed);
  if (
    (prevDerived && normalizedOverride === prevDerived) ||
    (nextDerived && normalizedOverride === nextDerived)
  ) {
    return '';
  }
  return currentRelayOverride;
}

export function resolveWizardDiagnosticsDraft(
  draft: WizardDraftConfig,
): { ok: true; config: RuntimeConfig; canSave: boolean } | { ok: false; error: string } {
  const appId = (draft.firebase.appId ?? '').trim();
  const fb: FirebasePublicConfig = {
    projectId: draft.firebase.projectId.trim(),
    senderId: draft.firebase.senderId.trim(),
    apiKey: draft.firebase.apiKey.trim(),
    senderAppId: draft.firebase.senderAppId.trim(),
    receiverAppId: draft.firebase.receiverAppId.trim(),
    ...(appId ? { appId } : {}),
  };

  if (
    [
      draft.supabaseUrl,
      draft.publishableKey,
      draft.relayUrl,
      fb.projectId,
      fb.senderId,
      fb.apiKey,
      appId,
      fb.senderAppId,
      fb.receiverAppId,
    ].some(containsForbiddenSecretPattern)
  ) {
    return { ok: false, error: STRINGS.config.secretKeyRejectedError };
  }

  const validOrigin = validateHttpsProjectUrl(draft.supabaseUrl);
  if (!validOrigin) {
    return { ok: false, error: STRINGS.config.urlRequiredError };
  }

  const relayRaw = draft.relayUrl.trim();
  const relayUrl = relayRaw ? normalizeRelayMountUrl(relayRaw) : deriveDefaultRelayUrl(validOrigin);
  if (!relayUrl) {
    return { ok: false, error: STRINGS.config.urlRequiredError };
  }

  const publishableKey = draft.publishableKey.trim();
  const config: RuntimeConfig = {
    supabaseUrl: validOrigin,
    publishableKey,
    relayUrl,
  };
  if (fb.projectId || fb.senderId || fb.apiKey || appId || fb.senderAppId || fb.receiverAppId) {
    config.firebase = fb;
  }

  return { ok: true, config, canSave: publishableKey.length > 0 };
}

export function extractSupabaseProjectRef(supabaseUrl: string): string | null {
  const origin = validateHttpsProjectUrl(supabaseUrl);
  if (!origin) return null;
  try {
    const host = new URL(origin).hostname.toLowerCase();
    const match = /^([a-z0-9]{20})\.supabase\.co$/.exec(host);
    return match && SUPABASE_REF_RE.test(match[1]!) ? match[1]! : null;
  } catch {
    return null;
  }
}

export interface SupabaseDashboardLinks {
  home: string;
  apiKeys: string;
  authProviders: string;
  authMfa: string;
  ref: string | null;
}

export function buildSupabaseDashboardLinks(supabaseUrl: string): SupabaseDashboardLinks {
  const ref = extractSupabaseProjectRef(supabaseUrl);
  const dashboardHome = 'https://supabase.com/dashboard';
  if (!ref || !SUPABASE_REF_RE.test(ref)) {
    return {
      home: dashboardHome,
      apiKeys: dashboardHome,
      authProviders: dashboardHome,
      authMfa: dashboardHome,
      ref: null,
    };
  }
  const projectBase = `https://supabase.com/dashboard/project/${ref}`;
  return {
    home: projectBase,
    apiKeys: `${projectBase}/settings/api-keys`,
    authProviders: `${projectBase}/auth/providers`,
    authMfa: `${projectBase}/auth/mfa`,
    ref,
  };
}

export function buildSetupWizardCommand(
  supabaseUrl: string,
  currentOrigin?: string | null,
): string {
  const ref = extractSupabaseProjectRef(supabaseUrl);
  const cleanOrigin = currentOrigin ? validateHttpsProjectUrl(currentOrigin) : null;
  const parts = ['node scripts/dev/setup_wizard.mjs'];
  if (ref && SUPABASE_REF_RE.test(ref)) {
    parts.push(`--ref ${ref}`);
  }
  if (cleanOrigin) {
    parts.push(`--origin ${cleanOrigin}`);
  }
  return parts.join(' ');
}

export function validateInviteInput(
  roleRaw: string,
  labelRaw: string,
  ttlRaw: string | number,
):
  | { ok: true; role: InviteRoleChoice; label: string; ttlMinutes: number }
  | { ok: false; error: string } {
  const role: InviteRoleChoice | null =
    roleRaw === 'sender'
      ? 'sender'
      : roleRaw === 'receiver'
        ? 'receiver'
        : roleRaw === 'both'
          ? 'both'
          : null;
  if (!role) {
    return { ok: false, error: STRINGS.errors.requestFailed };
  }

  const label = labelRaw.trim();
  const codePoints = [...label].length;
  // Match handler.mjs: 1..32 code points, no control chars or unpaired surrogates.
  if (codePoints < 1 || codePoints > 32 || /[\p{Cc}\p{Cs}]/u.test(label)) {
    return { ok: false, error: STRINGS.invites.validationLabel };
  }

  if (typeof ttlRaw === 'string' && ttlRaw.trim() === '') {
    return { ok: false, error: STRINGS.invites.validationTtl };
  }
  const ttl = typeof ttlRaw === 'number' ? ttlRaw : Number(String(ttlRaw).trim());
  const validTtl = ttl === 0 || (Number.isInteger(ttl) && ttl >= 1 && ttl <= 525600);
  if (!validTtl) {
    return { ok: false, error: STRINGS.invites.validationTtl };
  }

  return { ok: true, role, label, ttlMinutes: ttl };
}

export function formatInviteRoleBadge(role: InviteRoleChoice): string {
  switch (role) {
    case 'sender':
      return STRINGS.invites.roleBadgeSender;
    case 'receiver':
      return STRINGS.invites.roleBadgeReceiver;
    case 'both':
      return STRINGS.invites.roleBadgeBoth;
  }
}

export function formatInviteTtl(ttlMinutes: number): string {
  if (ttlMinutes === 0) return STRINGS.invites.neverExpireLabel;
  const preset = INVITE_TTL_PRESETS.find((p) => p.minutes === ttlMinutes);
  if (preset) return `${preset.label} (${ttlMinutes} ${STRINGS.invites.ttlUnit})`;
  return `${ttlMinutes} ${STRINGS.invites.ttlUnit}`;
}

export function formatHexGroups(hex: string, groupSize = 4): string {
  const clean = hex.trim().toLowerCase();
  const parts: string[] = [];
  for (let i = 0; i < clean.length; i += groupSize) {
    parts.push(clean.slice(i, i + groupSize));
  }
  return parts.join(' ');
}

export function shortHex(hex: string): string {
  if (hex.length <= 12) return hex;
  return `${hex.slice(0, 8)}...${hex.slice(-4)}`;
}

export function formatTimestamp(ms: number | null | undefined): string {
  if (typeof ms !== 'number' || !Number.isFinite(ms) || ms <= 0) {
    return STRINGS.devices.lastSeenNotTracked;
  }
  return new Date(ms).toLocaleString();
}

export function formatCountdownMs(ms: number): string {
  const totalSec = Math.max(0, Math.ceil(ms / 1000));
  const min = Math.floor(totalSec / 60);
  const sec = totalSec % 60;
  return `${min}:${String(sec).padStart(2, '0')}`;
}

export interface RouteClassification {
  status: RouteStatusKind;
  confirmationsMatch: boolean;
  canApprove: boolean;
  canCloseWindow: boolean;
  canUnpair: boolean;
}

export function classifyRoute(
  route: Route,
  installationsById: ReadonlyMap<string, Installation>,
): RouteClassification {
  const senderDev = installationsById.get(route.sender);
  const receiverDev = installationsById.get(route.receiver);
  const peerRevoked = Boolean(senderDev?.revoked || receiverDev?.revoked);

  const sc = route.sender_confirmation;
  const rc = route.receiver_confirmation;
  const hasBoth = sc !== null && rc !== null;
  const confirmationsMatch =
    hasBoth &&
    sc.nonce_hash === rc.nonce_hash &&
    sc.self_fp === rc.peer_fp &&
    rc.self_fp === sc.peer_fp;

  if (route.active && !peerRevoked) {
    return {
      status: 'active',
      confirmationsMatch,
      canApprove: false,
      canCloseWindow: true,
      canUnpair: true,
    };
  }

  if (peerRevoked) {
    return {
      status: 'revoked_peer',
      confirmationsMatch: false,
      canApprove: false,
      canCloseWindow: false,
      canUnpair: Boolean(route.active || sc || rc),
    };
  }

  if (hasBoth && confirmationsMatch) {
    return {
      status: 'ready',
      confirmationsMatch: true,
      canApprove: true,
      canCloseWindow: false,
      canUnpair: true,
    };
  }

  if (hasBoth && !confirmationsMatch) {
    return {
      status: 'mismatch',
      confirmationsMatch: false,
      canApprove: false,
      canCloseWindow: false,
      canUnpair: true,
    };
  }

  if (sc !== null || rc !== null) {
    return {
      status: 'awaiting_peer',
      confirmationsMatch: false,
      canApprove: false,
      canCloseWindow: false,
      canUnpair: true,
    };
  }

  return {
    status: 'inactive',
    confirmationsMatch: false,
    canApprove: false,
    canCloseWindow: false,
    canUnpair: false,
  };
}

export function classifyDeviceLifecycle(
  dev: Installation,
  routes: readonly Route[],
): DeviceLifecycleKind {
  if (dev.revoked) return 'revoked';
  const related = routes.filter((r) => r.sender === dev.id || r.receiver === dev.id);
  if (related.some((r) => r.active)) return 'route_active';
  if (related.some((r) => r.sender_confirmation !== null || r.receiver_confirmation !== null)) {
    return 'paired';
  }
  if (dev.has_push_token === true) return 'push_ready';
  return 'enrolled';
}

export function getActiveRoutesForReceiver(receiverId: string, routes: readonly Route[]): Route[] {
  return routes.filter((r) => r.receiver === receiverId && r.active);
}
