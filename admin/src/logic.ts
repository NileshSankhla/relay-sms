import { STRINGS } from './strings.js';
import type { DeviceRole, Installation, Route, RouteStatusKind } from './types.js';

const HEX_32_RE = /^[0-9a-f]{32}$/;
const HEX_64_RE = /^[0-9a-f]{64}$/;
const TOTP_CODE_RE = /^\d{6}$/;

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

export function validateInviteInput(
  roleRaw: string,
  labelRaw: string,
  ttlRaw: string | number,
): { ok: true; role: DeviceRole; label: string; ttlMinutes: number } | { ok: false; error: string } {
  const role: DeviceRole | null =
    roleRaw === 'sender' ? 'sender' : roleRaw === 'receiver' ? 'receiver' : null;
  if (!role) {
    return { ok: false, error: STRINGS.errors.requestFailed };
  }

  const label = labelRaw.trim();
  const codePoints = [...label].length;
  // Match handler.mjs: 1..32 code points, no control chars or unpaired surrogates.
  if (codePoints < 1 || codePoints > 32 || /[\p{Cc}\p{Cs}]/u.test(label)) {
    return { ok: false, error: STRINGS.invites.validationLabel };
  }

  const ttl = typeof ttlRaw === 'number' ? ttlRaw : Number(String(ttlRaw).trim());
  if (!Number.isInteger(ttl) || ttl < 1 || ttl > 1440) {
    return { ok: false, error: STRINGS.invites.validationTtl };
  }

  return { ok: true, role, label, ttlMinutes: ttl };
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

export function getActiveRoutesForReceiver(receiverId: string, routes: readonly Route[]): Route[] {
  return routes.filter((r) => r.receiver === receiverId && r.active);
}
