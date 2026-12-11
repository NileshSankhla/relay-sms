import { isValidHex32, isValidHex64, validateHttpsProjectUrl } from './logic.js';
import { parseJwtClaims } from './session.js';
import { STRINGS } from './strings.js';
import type {
  AuditListResponse,
  DeviceRole,
  HealthState,
  JwtClaims,
  RegistryResponse,
  Route,
  RuntimeConfig,
  ServerConfigPayload,
  TotpEnrollment,
  TotpFactor,
} from './types.js';

export type FetchLike = typeof fetch;

export class ApiError extends Error {
  readonly status: number;

  constructor(message: string, status = 0) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
  }
}

export async function loadRuntimeConfig(fetchImpl: FetchLike = fetch): Promise<ServerConfigPayload | null> {
  try {
    const res = await fetchImpl('./config.json', { method: 'GET', cache: 'no-store' });
    if (!res.ok) return null;
    const data = (await res.json()) as unknown;
    if (!data || typeof data !== 'object') return null;
    const rec = data as Record<string, unknown>;
    const configured = rec.configured === true;
    const supabaseUrl = typeof rec.supabaseUrl === 'string' ? rec.supabaseUrl : undefined;
    const publishableKey = typeof rec.publishableKey === 'string' ? rec.publishableKey : undefined;
    const out: ServerConfigPayload = { configured };
    if (supabaseUrl !== undefined) out.supabaseUrl = supabaseUrl;
    if (publishableKey !== undefined) out.publishableKey = publishableKey;
    return out;
  } catch {
    return null;
  }
}

export class RelayAdminApi {
  private readonly getConfig: () => RuntimeConfig;
  private readonly fetchImpl: FetchLike;

  constructor(getConfig: () => RuntimeConfig, fetchImpl: FetchLike = fetch) {
    this.getConfig = getConfig;
    // Never invoke browser fetch as a method on `this` (throws Window.fetch Illegal invocation).
    this.fetchImpl = (input, init) =>
      typeof globalThis.fetch === 'function' && fetchImpl === globalThis.fetch
        ? globalThis.fetch(input, init)
        : fetchImpl(input, init);
  }

  private requireValidConfig(): RuntimeConfig {
    const cfg = this.getConfig();
    const validOrigin = validateHttpsProjectUrl(cfg.supabaseUrl);
    if (!validOrigin) {
      throw new ApiError(STRINGS.config.urlRequiredError, 0);
    }
    const key = cfg.publishableKey.trim();
    if (!key) {
      throw new ApiError(STRINGS.config.keyRequiredError, 0);
    }
    return { supabaseUrl: validOrigin, publishableKey: key };
  }

  private async authRequest<T>(
    path: string,
    opts: { method?: 'GET' | 'POST' | 'DELETE'; token?: string; body?: unknown },
  ): Promise<T> {
    const cfg = this.requireValidConfig();
    const headers: Record<string, string> = {
      apikey: cfg.publishableKey,
    };
    if (opts.token) {
      headers.Authorization = `Bearer ${opts.token}`;
    }
    if (opts.body !== undefined) {
      headers['Content-Type'] = 'application/json';
    }

    let res: Response;
    try {
      const reqInit: RequestInit = {
        method: opts.method ?? 'GET',
        headers,
        cache: 'no-store',
        redirect: 'error',
      };
      if (opts.body !== undefined) {
        reqInit.body = JSON.stringify(opts.body);
      }
      res = await this.fetchImpl(`${cfg.supabaseUrl}/auth/v1${path}`, reqInit);
    } catch {
      const safePath = (path.split('?')[0] ?? path).replace(/(\/factors\/)[^/]+(?=\/|$)/g, '$1{id}');
      throw new ApiError(
        `${STRINGS.errors.network} (Supabase Auth ${opts.method ?? 'GET'} /auth/v1${safePath})`,
        0,
      );
    }

    let json: unknown = null;
    try {
      const text = await res.text();
      json = text ? JSON.parse(text) : null;
    } catch {
      json = null;
    }

    if (!res.ok) {
      if (res.status === 429) throw new ApiError(STRINGS.auth.rateLimitedNotice, 429);
      if (res.status === 401) throw new ApiError(STRINGS.auth.unauthorizedNotice, 401);
      if (res.status === 403) throw new ApiError(STRINGS.auth.forbiddenNotice, 403);
      throw new ApiError(STRINGS.errors.requestFailed, res.status);
    }
    return json as T;
  }

  private async relayPost<T>(path: string, aal2Token: string, body: unknown): Promise<T> {
    const cfg = this.requireValidConfig();
    let res: Response;
    try {
      // Relay Edge /v2/admin/* CORS allows ONLY Authorization and Content-Type (never apikey).
      res = await this.fetchImpl(`${cfg.supabaseUrl}/functions/v1/relay${path}`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${aal2Token}`,
        },
        body: JSON.stringify(body),
        cache: 'no-store',
        redirect: 'error',
      });
    } catch {
      throw new ApiError(`${STRINGS.errors.network} (Relay POST /functions/v1/relay${path})`, 0);
    }

    let json: unknown = null;
    try {
      const text = await res.text();
      json = text ? JSON.parse(text) : null;
    } catch {
      json = null;
    }

    if (!res.ok) {
      if (res.status === 401) throw new ApiError(STRINGS.auth.unauthorizedNotice, 401);
      if (res.status === 403) throw new ApiError(STRINGS.auth.forbiddenNotice, 403);
      if (res.status === 429) throw new ApiError(STRINGS.auth.rateLimitedNotice, 429);
      throw new ApiError(STRINGS.errors.requestFailed, res.status);
    }
    return json as T;
  }

  async signInWithPassword(
    email: string,
    password: string,
  ): Promise<{ accessToken: string; claims: JwtClaims }> {
    const data = await this.authRequest<{ access_token?: unknown }>('/token?grant_type=password', {
      method: 'POST',
      body: { email: email.trim(), password },
    }).catch((err: unknown) => {
      if (err instanceof ApiError && (err.status === 400 || err.status === 401 || err.status === 422)) {
        throw new ApiError(STRINGS.auth.invalidCredentials, err.status);
      }
      throw err;
    });

    const token = typeof data?.access_token === 'string' ? data.access_token : '';
    const claims = token ? parseJwtClaims(token) : null;
    if (!token || !claims) {
      throw new ApiError(STRINGS.errors.unexpectedResponse, 0);
    }
    return { accessToken: token, claims };
  }

  async listTotpFactors(accessToken: string): Promise<TotpFactor[]> {
    // GoTrue returns enrolled MFA factors on GET /auth/v1/user (`user.factors`); GET /auth/v1/factors is 405.
    const raw = await this.authRequest<unknown>('/user', {
      method: 'GET',
      token: accessToken,
    });
    let items: unknown[] = [];
    if (Array.isArray(raw)) {
      items = raw;
    } else if (raw && typeof raw === 'object') {
      const rec = raw as Record<string, unknown>;
      if (Array.isArray(rec.factors)) items = rec.factors;
      else if (Array.isArray(rec.all)) items = rec.all;
      else if (Array.isArray(rec.totp)) items = rec.totp;
    }

    const out: TotpFactor[] = [];
    for (const item of items) {
      if (!item || typeof item !== 'object') continue;
      const rec = item as Record<string, unknown>;
      if (typeof rec.id !== 'string' || typeof rec.factor_type !== 'string' || typeof rec.status !== 'string') {
        continue;
      }
      out.push({
        id: rec.id,
        factorType: rec.factor_type,
        status: rec.status,
        friendlyName: typeof rec.friendly_name === 'string' ? rec.friendly_name : null,
      });
    }
    return out;
  }

  async enrollTotp(accessToken: string, friendlyName: string): Promise<TotpEnrollment> {
    const raw = await this.authRequest<unknown>('/factors', {
      method: 'POST',
      token: accessToken,
      body: { factor_type: 'totp', friendly_name: friendlyName },
    });
    if (!raw || typeof raw !== 'object') {
      throw new ApiError(STRINGS.auth.mfaEnrollFailed, 0);
    }
    const rec = raw as Record<string, unknown>;
    const totp = rec.totp && typeof rec.totp === 'object' ? (rec.totp as Record<string, unknown>) : null;
    const factorId = typeof rec.id === 'string' ? rec.id : '';
    const secret = totp && typeof totp.secret === 'string' ? totp.secret : '';
    const uri = totp && typeof totp.uri === 'string' ? totp.uri : '';
    if (!factorId || !secret || !uri) {
      throw new ApiError(STRINGS.auth.mfaEnrollFailed, 0);
    }
    return { factorId, secret, uri };
  }

  async deleteFactorBestEffort(accessToken: string, factorId: string): Promise<void> {
    try {
      await this.authRequest<unknown>(`/factors/${encodeURIComponent(factorId)}`, {
        method: 'DELETE',
        token: accessToken,
      });
    } catch {
      // Best-effort cleanup of abandoned unverified factor
    }
  }

  async challengeAndVerifyTotp(
    accessToken: string,
    factorId: string,
    code: string,
  ): Promise<{ accessToken: string; claims: JwtClaims }> {
    const chal = await this.authRequest<{ id?: unknown }>(
      `/factors/${encodeURIComponent(factorId)}/challenge`,
      {
        method: 'POST',
        token: accessToken,
        body: {},
      },
    );
    const challengeId = typeof chal?.id === 'string' ? chal.id : '';
    if (!challengeId) {
      throw new ApiError(STRINGS.auth.mfaVerifyFailed, 0);
    }

    const ver = await this.authRequest<{ access_token?: unknown }>(
      `/factors/${encodeURIComponent(factorId)}/verify`,
      {
        method: 'POST',
        token: accessToken,
        body: { challenge_id: challengeId, code: code.trim() },
      },
    ).catch((err: unknown) => {
      if (err instanceof ApiError && (err.status === 400 || err.status === 401 || err.status === 422)) {
        throw new ApiError(STRINGS.auth.mfaVerifyFailed, err.status);
      }
      throw err;
    });

    const upgradedToken = typeof ver?.access_token === 'string' ? ver.access_token : '';
    const claims = upgradedToken ? parseJwtClaims(upgradedToken) : null;
    if (!upgradedToken || !claims || claims.aal !== 'aal2') {
      throw new ApiError(STRINGS.auth.mfaUpgradeRequired, 403);
    }
    return { accessToken: upgradedToken, claims };
  }

  async logoutBestEffort(accessToken: string | null): Promise<void> {
    if (!accessToken) return;
    try {
      const cfg = this.requireValidConfig();
      await this.fetchImpl(`${cfg.supabaseUrl}/auth/v1/logout?scope=local`, {
        method: 'POST',
        headers: {
          apikey: cfg.publishableKey,
          Authorization: `Bearer ${accessToken}`,
        },
        cache: 'no-store',
        redirect: 'error',
      });
    } catch {
      // Best-effort server logout; caller always wipes RAM state
    }
  }

  async probeHealth(adminApiOk: boolean | null): Promise<HealthState> {
    const cfg = this.getConfig();
    const validOrigin = validateHttpsProjectUrl(cfg.supabaseUrl);
    if (!validOrigin) {
      return {
        checked: false,
        publicHealthOk: null,
        publicHealthCorsBlocked: false,
        adminApiOk,
        detail: null,
      };
    }

    try {
      const res = await this.fetchImpl(`${validOrigin}/functions/v1/relay/health`, {
        method: 'GET',
        cache: 'no-store',
        redirect: 'error',
      });
      if (res.ok) {
        const body = (await res.json().catch(() => null)) as { ok?: unknown } | null;
        if (body && body.ok === true) {
          return {
            checked: true,
            publicHealthOk: true,
            publicHealthCorsBlocked: false,
            adminApiOk,
            detail: null,
          };
        }
      }
      return {
        checked: true,
        publicHealthOk: false,
        publicHealthCorsBlocked: false,
        adminApiOk,
        detail: `${STRINGS.health.httpStatusPrefix} ${res.status}`,
      };
    } catch {
      // Browser CORS on /health throws TypeError when Access-Control-Allow-Origin is omitted.
      return {
        checked: true,
        publicHealthOk: null,
        publicHealthCorsBlocked: true,
        adminApiOk,
        detail: null,
      };
    }
  }

  async fetchRegistry(aal2Token: string): Promise<RegistryResponse> {
    const data = await this.relayPost<unknown>('/v2/admin/registry', aal2Token, {});
    if (!data || typeof data !== 'object') {
      throw new ApiError(STRINGS.errors.unexpectedResponse, 0);
    }
    const rec = data as Record<string, unknown>;
    if (!Array.isArray(rec.installations) || !Array.isArray(rec.routes)) {
      throw new ApiError(STRINGS.errors.unexpectedResponse, 0);
    }
    return data as RegistryResponse;
  }

  async fetchAuditList(aal2Token: string): Promise<AuditListResponse> {
    const data = await this.relayPost<unknown>('/v2/admin/audit-list', aal2Token, {});
    if (!data || typeof data !== 'object') {
      throw new ApiError(STRINGS.errors.unexpectedResponse, 0);
    }
    const rec = data as Record<string, unknown>;
    if (!Array.isArray(rec.entries)) {
      throw new ApiError(STRINGS.errors.unexpectedResponse, 0);
    }
    return data as AuditListResponse;
  }

  async createInvite(
    aal2Token: string,
    input: { role: DeviceRole; label: string; ttl_minutes: number },
  ): Promise<string> {
    const data = await this.relayPost<{ invite?: unknown }>('/v2/admin/create-invite', aal2Token, input);
    const invite = typeof data?.invite === 'string' ? data.invite : '';
    if (!isValidHex64(invite)) {
      throw new ApiError(STRINGS.errors.unexpectedResponse, 0);
    }
    return invite;
  }

  async approveRoute(
    aal2Token: string,
    input: { sender: string; receiver: string; nonce_hash: string; sender_fp: string; receiver_fp: string },
  ): Promise<void> {
    if (
      !isValidHex32(input.sender) ||
      !isValidHex32(input.receiver) ||
      !isValidHex64(input.nonce_hash) ||
      !isValidHex32(input.sender_fp) ||
      !isValidHex32(input.receiver_fp)
    ) {
      throw new ApiError(STRINGS.errors.requestFailed, 400);
    }
    await this.relayPost<{ ok: true }>('/v2/admin/approve-route', aal2Token, input);
  }

  async closeWindow(aal2Token: string, sender: string, receiver: string): Promise<void> {
    if (!isValidHex32(sender) || !isValidHex32(receiver)) {
      throw new ApiError(STRINGS.errors.requestFailed, 400);
    }
    await this.relayPost<{ ok: true }>('/v2/admin/close-window', aal2Token, { sender, receiver });
  }

  async closeAllWindowsForReceiver(
    aal2Token: string,
    receiverId: string,
    routes: readonly Route[],
  ): Promise<number> {
    const activeRoutes = routes.filter((r) => r.receiver === receiverId && r.active);
    let closed = 0;
    for (const r of activeRoutes) {
      await this.closeWindow(aal2Token, r.sender, r.receiver);
      closed++;
    }
    return closed;
  }

  async unpair(aal2Token: string, sender: string, receiver: string): Promise<void> {
    if (!isValidHex32(sender) || !isValidHex32(receiver)) {
      throw new ApiError(STRINGS.errors.requestFailed, 400);
    }
    await this.relayPost<{ ok: true }>('/v2/admin/unpair', aal2Token, { sender, receiver });
  }

  async revokeInstallation(aal2Token: string, id: string): Promise<void> {
    if (!isValidHex32(id)) {
      throw new ApiError(STRINGS.errors.requestFailed, 400);
    }
    await this.relayPost<{ ok: true }>('/v2/admin/revoke-installation', aal2Token, { id });
  }
}
