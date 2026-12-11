export type DeviceRole = 'sender' | 'receiver';

export interface FirebasePublicConfig {
  projectId: string;
  senderId: string;
  apiKey: string;
  senderAppId: string;
  receiverAppId: string;
}

export interface RuntimeConfig {
  supabaseUrl: string;
  publishableKey: string;
  relayUrl?: string;
  firebase?: FirebasePublicConfig;
}

export interface ServerConfigPayload {
  configured?: boolean;
  supabaseUrl?: string;
  publishableKey?: string;
}

export interface JwtClaims {
  sub: string;
  aal: string;
  exp: number;
  email: string | null;
}

export interface TotpFactor {
  id: string;
  factorType: string;
  status: string;
  friendlyName: string | null;
}

export interface TotpEnrollment {
  factorId: string;
  secret: string;
  uri: string;
}

export interface Confirmation {
  nonce_hash: string;
  self_fp: string;
  peer_fp: string;
}

export interface Installation {
  id: string;
  role: DeviceRole;
  label: string;
  revoked: boolean;
  last_seen_ms?: number | null;
}

export interface Route {
  sender: string;
  receiver: string;
  active: boolean;
  sender_confirmation: Confirmation | null;
  receiver_confirmation: Confirmation | null;
}

export interface RegistryResponse {
  installations: Installation[];
  routes: Route[];
}

export interface AuditEntry {
  action: string;
  at_ms: number;
}

export interface AuditListResponse {
  entries: AuditEntry[];
}

export interface IssuedInvite {
  invite: string;
  role: DeviceRole;
  label: string;
  ttlMinutes: number;
  issuedAtMs: number;
}

export type AuthStage = 'signed_out' | 'mfa_verify' | 'mfa_enroll' | 'authenticated';

export interface HealthState {
  checked: boolean;
  publicHealthOk: boolean | null;
  publicHealthCorsBlocked: boolean;
  adminApiOk: boolean | null;
  detail: string | null;
}

export type RouteStatusKind =
  | 'active'
  | 'ready'
  | 'awaiting_peer'
  | 'mismatch'
  | 'revoked_peer'
  | 'inactive';
