export type DeviceRole = 'sender' | 'receiver';
export type InviteRoleChoice = DeviceRole | 'both';

export interface FirebasePublicConfig {
  projectId: string;
  senderId: string;
  apiKey: string;
  appId?: string;
  senderAppId: string;
  receiverAppId: string;
}

export interface RuntimeConfig {
  supabaseUrl: string;
  publishableKey: string;
  relayUrl?: string;
  firebase?: FirebasePublicConfig;
}

export interface WizardDraftConfig {
  supabaseUrl: string;
  publishableKey: string;
  relayUrl: string;
  firebase: FirebasePublicConfig;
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
  has_push_token?: boolean;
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
  fcm_configured?: boolean;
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
  role: InviteRoleChoice;
  label: string;
  ttlMinutes: number;
  issuedAtMs: number;
  senderInvite?: string;
  receiverInvite?: string;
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

export type DeviceLifecycleKind =
  | 'enrolled'
  | 'push_ready'
  | 'paired'
  | 'route_active'
  | 'revoked';

export interface InviteTtlPreset {
  id: '1h' | '24h' | '7d' | '30d' | 'never';
  minutes: number;
  label: string;
}

export type DiagnosticStatus = 'pass' | 'warn' | 'fail' | 'pending';

export type DiagnosticCheckId =
  | 'edge_health'
  | 'auth_settings'
  | 'admin_access'
  | 'fcm_secrets'
  | 'device_push';

export interface DiagnosticCheckItem {
  id: DiagnosticCheckId;
  label: string;
  status: DiagnosticStatus;
  summary: string;
  detail?: string;
}

export interface IntegrationDiagnosticReport {
  checkedAtMs: number;
  edgeReachable: boolean;
  corsOk: boolean;
  authReachable: boolean;
  emailSignupDisabled: boolean | null;
  adminVerified: boolean | null;
  fcmConfigured: boolean | null;
  totalDevices: number;
  pushReadyDevices: number;
  checks: DiagnosticCheckItem[];
}
