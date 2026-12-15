import type {
  AuditEntry,
  AuthStage,
  HealthState,
  Installation,
  IntegrationDiagnosticReport,
  IssuedInvite,
  JwtClaims,
  Route,
  RuntimeConfig,
  TotpEnrollment,
  TotpFactor,
} from './types.js';

export const IDLE_TIMEOUT_MS = 600_000; // 10 minutes

const KEY_ACCESS_TOKEN = 'access_token';
const KEY_CLAIMS = 'claims';
const KEY_STAGE = 'stage';
const KEY_FACTORS = 'factors';
const KEY_ENROLLMENT = 'enrollment';
const KEY_ISSUED_INVITE = 'issued_invite';
const KEY_INSTALLATIONS = 'installations';
const KEY_ROUTES = 'routes';
const KEY_AUDIT = 'audit';
const KEY_FCM_CONFIGURED = 'fcm_configured';
const KEY_LAST_SYNCED_MS = 'last_synced_ms';
const KEY_LAST_ACTIVITY_MS = 'last_activity_ms';
const KEY_HEALTH = 'health';
const KEY_DIAGNOSTICS = 'diagnostics';

function decodeBase64UrlToUtf8(input: string): string {
  const normalized = input.replace(/-/g, '+').replace(/_/g, '/');
  const padLen = (4 - (normalized.length % 4)) % 4;
  const padded = normalized + '='.repeat(padLen);
  const binary = atob(padded);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i);
  }
  return new TextDecoder('utf-8', { fatal: true }).decode(bytes);
}

export function parseJwtClaims(token: string): JwtClaims | null {
  try {
    const parts = token.split('.');
    if (parts.length !== 3 || !parts[1]) return null;
    const parsed = JSON.parse(decodeBase64UrlToUtf8(parts[1])) as Record<string, unknown>;
    const sub = typeof parsed.sub === 'string' ? parsed.sub : '';
    const aal = typeof parsed.aal === 'string' ? parsed.aal : '';
    const exp = typeof parsed.exp === 'number' && Number.isFinite(parsed.exp) ? parsed.exp : 0;
    const email = typeof parsed.email === 'string' ? parsed.email : null;
    if (!sub || !exp) return null;
    return { sub, aal, exp, email };
  } catch {
    return null;
  }
}

export type ExpiryReason = 'idle' | 'token_expired';

export class AdminSessionStore {
  // Strictly in-memory state via Map only (zero Web Storage / cookies / IndexedDB).
  private readonly state = new Map<string, unknown>();
  private config: RuntimeConfig = { supabaseUrl: '', publishableKey: '' };
  private preconfigured = false;
  private readonly now: () => number;

  constructor(nowFn: () => number = () => Date.now()) {
    this.now = nowFn;
    this.resetSessionState();
  }

  private resetSessionState(): void {
    this.state.clear();
    this.state.set(KEY_STAGE, 'signed_out' satisfies AuthStage);
    this.state.set(KEY_FACTORS, [] as TotpFactor[]);
    this.state.set(KEY_INSTALLATIONS, [] as Installation[]);
    this.state.set(KEY_ROUTES, [] as Route[]);
    this.state.set(KEY_AUDIT, [] as AuditEntry[]);
    this.state.set(KEY_FCM_CONFIGURED, null);
    this.state.set(KEY_HEALTH, {
      checked: false,
      publicHealthOk: null,
      publicHealthCorsBlocked: false,
      adminApiOk: null,
      detail: null,
    } satisfies HealthState);
    this.state.set(KEY_DIAGNOSTICS, null);
  }

  setConfig(config: RuntimeConfig, preconfigured = false): void {
    const clean: RuntimeConfig = {
      supabaseUrl: config.supabaseUrl.trim().replace(/\/+$/, ''),
      publishableKey: config.publishableKey.trim(),
    };
    if (config.relayUrl?.trim()) clean.relayUrl = config.relayUrl.trim();
    if (config.firebase) {
      const appId = config.firebase.appId?.trim() ?? '';
      clean.firebase = {
        projectId: config.firebase.projectId.trim(),
        senderId: config.firebase.senderId.trim(),
        apiKey: config.firebase.apiKey.trim(),
        senderAppId: config.firebase.senderAppId.trim(),
        receiverAppId: config.firebase.receiverAppId.trim(),
        ...(appId ? { appId } : {}),
      };
    }
    this.config = clean;
    this.preconfigured = preconfigured;
  }

  getConfig(): RuntimeConfig {
    return {
      ...this.config,
      ...(this.config.firebase ? { firebase: { ...this.config.firebase } } : {}),
    };
  }

  isPreconfigured(): boolean {
    return this.preconfigured;
  }

  hasConfig(): boolean {
    return this.config.supabaseUrl.length > 0 && this.config.publishableKey.length > 0;
  }

  getStage(): AuthStage {
    return (this.state.get(KEY_STAGE) as AuthStage | undefined) ?? 'signed_out';
  }

  getAccessToken(): string | null {
    return (this.state.get(KEY_ACCESS_TOKEN) as string | undefined) ?? null;
  }

  getClaims(): JwtClaims | null {
    return (this.state.get(KEY_CLAIMS) as JwtClaims | undefined) ?? null;
  }

  getFactors(): TotpFactor[] {
    return (this.state.get(KEY_FACTORS) as TotpFactor[] | undefined) ?? [];
  }

  getEnrollment(): TotpEnrollment | null {
    return (this.state.get(KEY_ENROLLMENT) as TotpEnrollment | undefined) ?? null;
  }

  getIssuedInvite(): IssuedInvite | null {
    return (this.state.get(KEY_ISSUED_INVITE) as IssuedInvite | undefined) ?? null;
  }

  getInstallations(): Installation[] {
    return (this.state.get(KEY_INSTALLATIONS) as Installation[] | undefined) ?? [];
  }

  getRoutes(): Route[] {
    return (this.state.get(KEY_ROUTES) as Route[] | undefined) ?? [];
  }

  getAuditEntries(): AuditEntry[] {
    return (this.state.get(KEY_AUDIT) as AuditEntry[] | undefined) ?? [];
  }

  getFcmConfigured(): boolean | null {
    const val = this.state.get(KEY_FCM_CONFIGURED);
    return typeof val === 'boolean' ? val : null;
  }

  getLastSyncedMs(): number | null {
    return (this.state.get(KEY_LAST_SYNCED_MS) as number | undefined) ?? null;
  }

  getHealth(): HealthState {
    return (
      (this.state.get(KEY_HEALTH) as HealthState | undefined) ?? {
        checked: false,
        publicHealthOk: null,
        publicHealthCorsBlocked: false,
        adminApiOk: null,
        detail: null,
      }
    );
  }

  setHealth(health: HealthState): void {
    this.state.set(KEY_HEALTH, health);
  }

  getDiagnostics(): IntegrationDiagnosticReport | null {
    return (this.state.get(KEY_DIAGNOSTICS) as IntegrationDiagnosticReport | undefined) ?? null;
  }

  setDiagnostics(report: IntegrationDiagnosticReport | null): void {
    this.state.set(KEY_DIAGNOSTICS, report);
  }

  beginMfaVerify(accessToken: string, claims: JwtClaims, factors: TotpFactor[]): void {
    this.state.set(KEY_ACCESS_TOKEN, accessToken);
    this.state.set(KEY_CLAIMS, claims);
    this.state.set(KEY_FACTORS, factors);
    this.state.delete(KEY_ENROLLMENT);
    this.state.set(KEY_STAGE, 'mfa_verify' satisfies AuthStage);
    this.touchActivity();
  }

  beginMfaEnroll(accessToken: string, claims: JwtClaims, enrollment: TotpEnrollment): void {
    this.state.set(KEY_ACCESS_TOKEN, accessToken);
    this.state.set(KEY_CLAIMS, claims);
    this.state.set(KEY_FACTORS, [] as TotpFactor[]);
    this.state.set(KEY_ENROLLMENT, enrollment);
    this.state.set(KEY_STAGE, 'mfa_enroll' satisfies AuthStage);
    this.touchActivity();
  }

  completeAuthentication(accessToken: string, claims: JwtClaims): void {
    if (claims.aal !== 'aal2') {
      throw new Error('Expected aal2 claim for authenticated session.');
    }
    this.state.set(KEY_ACCESS_TOKEN, accessToken);
    this.state.set(KEY_CLAIMS, claims);
    this.state.delete(KEY_ENROLLMENT);
    this.state.delete(KEY_FACTORS);
    this.state.set(KEY_STAGE, 'authenticated' satisfies AuthStage);
    this.touchActivity();
  }

  setDashboardData(
    installations: Installation[],
    routes: Route[],
    audit: AuditEntry[],
    fcmConfigured: boolean | null = null,
  ): void {
    this.state.set(KEY_INSTALLATIONS, installations);
    this.state.set(KEY_ROUTES, routes);
    this.state.set(KEY_AUDIT, audit);
    this.state.set(KEY_FCM_CONFIGURED, fcmConfigured);
    this.state.set(KEY_LAST_SYNCED_MS, this.now());
  }

  setIssuedInvite(invite: IssuedInvite): void {
    this.state.set(KEY_ISSUED_INVITE, invite);
  }

  clearIssuedInvite(): void {
    this.state.delete(KEY_ISSUED_INVITE);
  }

  clearSession(): void {
    this.resetSessionState();
  }

  touchActivity(): void {
    if (this.getStage() === 'signed_out') return;
    this.state.set(KEY_LAST_ACTIVITY_MS, this.now());
  }

  getRemainingIdleMs(): number {
    const last = this.state.get(KEY_LAST_ACTIVITY_MS) as number | undefined;
    if (typeof last !== 'number') return IDLE_TIMEOUT_MS;
    return Math.max(0, IDLE_TIMEOUT_MS - (this.now() - last));
  }

  checkExpiration(): ExpiryReason | null {
    const stage = this.getStage();
    if (stage === 'signed_out') return null;

    const lastActivity = this.state.get(KEY_LAST_ACTIVITY_MS) as number | undefined;
    if (typeof lastActivity === 'number' && this.now() - lastActivity >= IDLE_TIMEOUT_MS) {
      return 'idle';
    }

    const claims = this.getClaims();
    if (!claims || claims.exp * 1000 <= this.now()) {
      return 'token_expired';
    }

    return null;
  }
}
