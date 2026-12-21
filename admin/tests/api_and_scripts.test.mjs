import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, mkdirSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs';
import https from 'node:https';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { loadAdminModules } from './_load_src.mjs';
import {
  loadOrPreloadRuntimeConfig,
  parseStartArgs,
  startAdminServer,
} from '../../scripts/dev/start_admin.mjs';
import {
  parseBootstrapArgs,
  sanitizeSecretError,
  verifyTargetRef,
} from '../../scripts/dev/bootstrap_admin.mjs';
import {
  buildAdminConfigHashUrl,
  buildSecretsEnvFilePayload,
  extractGoogleServicesConfig,
  isMainModule,
  parseFcmServiceAccountJson,
  parseSetupArgs,
  resolveSupabaseCli,
  sanitizeSecretError as sanitizeWizardError,
  selectResolvedCliBinary,
  validateHttpsOrigin,
  withTempSecretEnvFile,
} from '../../scripts/dev/setup_wizard.mjs';
import {
  findUiNodeBounds,
  findUiNodeText,
  isMainModule as isT2MainModule,
  parseArgs as parseT2Args,
  resolveFirebaseConfig as resolveT2FirebaseConfig,
} from '../../scripts/e2e/t2_synthetic_sender.mjs';

const adminDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const repoRoot = path.resolve(adminDir, '..');

const loaded = await loadAdminModules(['api', 'instance_store']);
const { RelayAdminApi, loadRuntimeConfig, runIntegrationDiagnostics } = loaded.mods.api;
const { parseConfigFromUrlHash } = loaded.mods.instance_store;

test.after(() => loaded.cleanup());

function makeJwt(aal) {
  const b64 = (obj) => Buffer.from(JSON.stringify(obj), 'utf8').toString('base64url');
  return `${b64({ alg: 'ES256' })}.${b64({
    sub: '11111111-2222-4333-8444-555555555555',
    aal,
    exp: Math.floor(Date.now() / 1000) + 600,
    email: 'admin@example.com',
  })}.sig`;
}

test('RelayAdminApi GoTrue auth, TOTP enroll/verify, and Relay Edge calls enforce exact header & payload contracts', async () => {
  const calls = [];
  const aal1 = makeJwt('aal1');
  const aal2 = makeJwt('aal2');
  const s1 = '00'.repeat(16);
  const s2 = '11'.repeat(16);
  const r1 = '22'.repeat(16);

  const mockFetch = async (url, init = {}) => {
    calls.push({
      url: String(url),
      method: init.method ?? 'GET',
      headers: init.headers ?? {},
      body: init.body,
    });
    const u = String(url);
    if (u.endsWith('/auth/v1/token?grant_type=password')) {
      return new Response(JSON.stringify({ access_token: aal1 }), { status: 200 });
    }
    if (u.endsWith('/auth/v1/user') && (init.method ?? 'GET') === 'GET') {
      return new Response(JSON.stringify({ id: '11111111-2222-4333-8444-555555555555' }), {
        status: 200,
      });
    }
    if (u.endsWith('/auth/v1/factors') && (init.method ?? 'GET') === 'GET') {
      return new Response('', { status: 405, headers: { allow: 'POST' } });
    }
    if (u.endsWith('/auth/v1/factors') && init.method === 'POST') {
      return new Response(
        JSON.stringify({
          id: 'fac-1',
          totp: { secret: 'BASE32SECRET', uri: 'otpauth://totp/Relay?secret=BASE32SECRET' },
        }),
        { status: 200 },
      );
    }
    if (u.endsWith('/auth/v1/factors/fac-1/challenge')) {
      return new Response(JSON.stringify({ id: 'chal-1' }), { status: 200 });
    }
    if (u.endsWith('/auth/v1/factors/fac-1/verify')) {
      return new Response(JSON.stringify({ access_token: aal2 }), { status: 200 });
    }
    if (u.endsWith('/functions/v1/relay/health')) {
      throw new TypeError('CORS blocked');
    }
    if (u.endsWith('/functions/v1/relay/v2/admin/create-invite')) {
      return new Response(JSON.stringify({ invite: 'ab'.repeat(32) }), { status: 200 });
    }
    if (u.endsWith('/functions/v1/relay/v2/admin/close-window')) {
      return new Response(JSON.stringify({ ok: true }), { status: 200 });
    }
    if (u.endsWith('/functions/v1/relay/v2/admin/registry')) {
      return new Response(JSON.stringify({ installations: [], routes: [] }), { status: 200 });
    }
    if (u.endsWith('/auth/v1/logout?scope=local')) {
      return new Response('', { status: 204 });
    }
    return new Response(JSON.stringify({ error: 'request_failed' }), { status: 404 });
  };

  const api = new RelayAdminApi(
    () => ({ supabaseUrl: 'https://demo.supabase.co', publishableKey: 'sb_publishable_demo' }),
    mockFetch,
  );

  const login = await api.signInWithPassword('admin@example.com', 'supersecret123');
  assert.equal(login.claims.aal, 'aal1');
  const factors = await api.listTotpFactors(login.accessToken);
  assert.deepEqual(factors, []);

  // Verify user.factors array returned by GoTrue GET /auth/v1/user is parsed cleanly
  const verifiedApi = new RelayAdminApi(
    () => ({ supabaseUrl: 'https://demo.supabase.co', publishableKey: 'sb_publishable_demo' }),
    async (url, init = {}) => {
      assert(String(url).endsWith('/auth/v1/user'));
      assert.equal(init.method ?? 'GET', 'GET');
      return new Response(
        JSON.stringify({
          id: '11111111-2222-4333-8444-555555555555',
          factors: [
            {
              id: 'fac-verified',
              factor_type: 'totp',
              status: 'verified',
              friendly_name: 'Admin TOTP',
            },
          ],
        }),
        { status: 200 },
      );
    },
  );
  assert.deepEqual(await verifiedApi.listTotpFactors(login.accessToken), [
    { id: 'fac-verified', factorType: 'totp', status: 'verified', friendlyName: 'Admin TOTP' },
  ]);

  const enrolled = await api.enrollTotp(login.accessToken, 'relay-admin');
  assert.equal(enrolled.factorId, 'fac-1');
  const upgraded = await api.challengeAndVerifyTotp(login.accessToken, enrolled.factorId, '123456');
  assert.equal(upgraded.claims.aal, 'aal2');

  const inv = await api.createInvite(upgraded.accessToken, {
    role: 'sender',
    label: 'Dad',
    ttl_minutes: 60,
  });
  assert.equal(inv, 'ab'.repeat(32));

  // Verify Relay Edge /v2/admin/* does NOT include apikey header (CORS preflight only permits Authorization + Content-Type)
  const inviteCall = calls.find((c) => c.url.endsWith('/v2/admin/create-invite'));
  assert.equal(inviteCall.headers.apikey, undefined);
  assert.equal(inviteCall.headers.Authorization, `Bearer ${aal2}`);

  // Close All Windows for receiver r1 closes only active routes targeting r1
  const closedCount = await api.closeAllWindowsForReceiver(upgraded.accessToken, r1, [
    {
      sender: s1,
      receiver: r1,
      active: true,
      sender_confirmation: null,
      receiver_confirmation: null,
    },
    {
      sender: s2,
      receiver: r1,
      active: false,
      sender_confirmation: null,
      receiver_confirmation: null,
    },
    {
      sender: s1,
      receiver: '33'.repeat(16),
      active: true,
      sender_confirmation: null,
      receiver_confirmation: null,
    },
  ]);
  assert.equal(closedCount, 1);
  const closeCalls = calls.filter((c) => c.url.endsWith('/v2/admin/close-window'));
  assert.equal(closeCalls.length, 1);
  assert.deepEqual(JSON.parse(closeCalls[0].body), { sender: s1, receiver: r1 });

  // Graceful /health CORS fallback
  const health = await api.probeHealth(true);
  assert.equal(health.publicHealthCorsBlocked, true);
  assert.equal(health.adminApiOk, true);

  await api.logoutBestEffort(upgraded.accessToken);
  assert(calls.some((c) => c.url.endsWith('/auth/v1/logout?scope=local')));
});

test('network errors identify the endpoint without exposing query strings or factor IDs', async () => {
  const api = new RelayAdminApi(
    () => ({ supabaseUrl: 'https://demo.supabase.co', publishableKey: 'sb_publishable_demo' }),
    async () => {
      throw new TypeError('Failed to fetch');
    },
  );

  await assert.rejects(
    api.signInWithPassword('admin@example.com', 'test-password'),
    /Supabase Auth POST \/auth\/v1\/token/,
  );
  await assert.rejects(
    api.challengeAndVerifyTotp('fixture-session', 'factor-id-123', '123456'),
    /Supabase Auth POST \/auth\/v1\/factors\/\{id\}\/challenge/,
  );
  await assert.rejects(
    api.fetchRegistry('fixture-session'),
    /Relay POST \/functions\/v1\/relay\/v2\/admin\/registry/,
  );
});

test('RelayAdminApi invokes fetch without binding this to the RelayAdminApi instance (prevents Window.fetch Illegal invocation)', async () => {
  const originalFetch = globalThis.fetch;
  const seenUrls = [];
  function strictWindowFetch(url) {
    if (this !== undefined && this !== globalThis) {
      throw new TypeError("Failed to execute 'fetch' on 'Window': Illegal invocation");
    }
    const u = String(url);
    seenUrls.push(u);
    if (u.endsWith('/functions/v1/relay/health')) {
      return Promise.resolve(new Response(JSON.stringify({ ok: true }), { status: 200 }));
    }
    if (u.endsWith('/auth/v1/token?grant_type=password')) {
      return Promise.resolve(
        new Response(JSON.stringify({ access_token: makeJwt('aal1') }), { status: 200 }),
      );
    }
    if (u.endsWith('/functions/v1/relay/v2/admin/registry')) {
      return Promise.resolve(
        new Response(JSON.stringify({ installations: [], routes: [] }), { status: 200 }),
      );
    }
    if (u.endsWith('/auth/v1/logout?scope=local')) {
      return Promise.resolve(new Response('', { status: 204 }));
    }
    return Promise.resolve(new Response(JSON.stringify({ error: 'unexpected' }), { status: 404 }));
  }

  try {
    globalThis.fetch = strictWindowFetch;
    const defaultApi = new RelayAdminApi(() => ({
      supabaseUrl: 'https://demo.supabase.co',
      publishableKey: 'sb_publishable_demo',
    }));

    const health1 = await defaultApi.probeHealth(null);
    assert.equal(health1.publicHealthOk, true);
    assert.equal(health1.publicHealthCorsBlocked, false);

    const login1 = await defaultApi.signInWithPassword('admin@example.com', 'supersecret123');
    assert.equal(login1.claims.aal, 'aal1');

    const reg1 = await defaultApi.fetchRegistry(makeJwt('aal2'));
    assert.deepEqual(reg1, { installations: [], routes: [] });

    await defaultApi.logoutBestEffort(login1.accessToken);
    assert(seenUrls.some((u) => u.endsWith('/auth/v1/logout?scope=local')));

    const explicitApi = new RelayAdminApi(
      () => ({ supabaseUrl: 'https://demo.supabase.co', publishableKey: 'sb_publishable_demo' }),
      strictWindowFetch,
    );
    const health2 = await explicitApi.probeHealth(null);
    assert.equal(health2.publicHealthOk, true);
    const login2 = await explicitApi.signInWithPassword('admin@example.com', 'supersecret123');
    assert.equal(login2.claims.aal, 'aal1');
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test('loadRuntimeConfig parses app-relative config.json', async () => {
  let requestedUrl;
  const cfg = await loadRuntimeConfig(async (url) => {
    requestedUrl = String(url);
    return new Response(
      JSON.stringify({
        configured: true,
        supabaseUrl: 'https://demo.supabase.co',
        publishableKey: 'sb_publishable_demo',
      }),
      { status: 200 },
    );
  });
  assert.equal(requestedUrl, './config.json');
  assert.deepEqual(cfg, {
    configured: true,
    supabaseUrl: 'https://demo.supabase.co',
    publishableKey: 'sb_publishable_demo',
  });
});

test('scripts/dev/start_admin.mjs generates 0600 certs outside repo and serves dist with strict CSP & Cache-Control: no-store', async () => {
  const tmpSecrets = mkdtempSync(path.join(os.tmpdir(), 'relaysms-tls-test-'));
  const tmpAdminDir = mkdtempSync(path.join(os.tmpdir(), 'relaysms-cfg-test-'));
  writeFileSync(
    path.join(tmpAdminDir, 'config.local.json'),
    JSON.stringify({
      supabaseUrl: 'https://demo.supabase.co',
      publishableKey: 'sb_publishable_test',
    }),
  );

  const started = await startAdminServer({
    args: { port: 0, ref: null, url: null, key: null, help: false },
    adminDir: tmpAdminDir,
    distDir: path.join(adminDir, 'dist'),
    secretsDir: tmpSecrets,
    env: {},
  });

  try {
    const certStat = statSync(path.join(tmpSecrets, 'relaysms-admin-local-cert.pem'));
    const keyStat = statSync(path.join(tmpSecrets, 'relaysms-admin-local-key.pem'));
    assert.equal(certStat.mode & 0o777, 0o600);
    assert.equal(keyStat.mode & 0o777, 0o600);

    const requestPath = (reqPath, method = 'GET') =>
      new Promise((resolve, reject) => {
        const req = https.request(
          `${started.origin}${reqPath}`,
          { method, rejectUnauthorized: false },
          (res) => {
            const chunks = [];
            res.on('data', (c) => chunks.push(c));
            res.on('end', () => {
              resolve({
                status: res.statusCode,
                headers: res.headers,
                body: Buffer.concat(chunks).toString('utf8'),
              });
            });
          },
        );
        req.on('error', reject);
        req.end();
      });

    const idx = await requestPath('/');
    assert.equal(idx.status, 200);
    assert.equal(idx.headers['x-frame-options'], 'DENY');
    assert.equal(idx.headers['referrer-policy'], 'no-referrer');
    assert.equal(idx.headers['x-content-type-options'], 'nosniff');
    assert.equal(idx.headers['cache-control'], 'no-store');
    assert(idx.headers['content-security-policy'].includes("frame-ancestors 'none'"));
    assert(
      idx.headers['content-security-policy'].includes("connect-src 'self' https://*.supabase.co"),
    );
    assert(!idx.headers['content-security-policy'].includes("'unsafe-inline'"));
    assert.equal(idx.body, readFileSync(path.join(adminDir, 'dist', 'index.html'), 'utf8'));

    const cfg = await requestPath('/config.json');
    assert.equal(cfg.status, 200);
    assert.equal(cfg.headers['cache-control'], 'no-store');
    assert.deepEqual(JSON.parse(cfg.body), {
      configured: true,
      supabaseUrl: 'https://demo.supabase.co',
      publishableKey: 'sb_publishable_test',
    });

    const missing = await requestPath('/../package.json');
    assert.equal(missing.status, 404);

    const post = await requestPath('/', 'POST');
    assert.equal(post.status, 405);
  } finally {
    await new Promise((resolve) => started.server.close(resolve));
    rmSync(tmpSecrets, { recursive: true, force: true });
    rmSync(tmpAdminDir, { recursive: true, force: true });
  }
});

test('scripts/dev/start_admin.mjs rejects secret fields in config.local.json and invalid ports', () => {
  assert.throws(() => parseStartArgs(['--port', '0']), /Invalid --port/);
  assert.throws(() => parseStartArgs(['--port', '70000']), /Invalid --port/);
  const tmpDir = mkdtempSync(path.join(os.tmpdir(), 'relaysms-badcfg-'));
  try {
    writeFileSync(
      path.join(tmpDir, 'config.local.json'),
      JSON.stringify({ supabaseUrl: 'https://demo.supabase.co', secretKey: 'sb_secret_nope' }),
    );
    assert.throws(
      () =>
        loadOrPreloadRuntimeConfig({
          args: { port: 4173, ref: null, url: null, key: null, help: false },
          env: {},
          adminDir: tmpDir,
        }),
      /forbidden/i,
    );
  } finally {
    rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('scripts/dev/bootstrap_admin.mjs validates args, scrubs secrets, and passes node --check', () => {
  assert.throws(() => parseBootstrapArgs(['--password', 'abc']), /Refusing --password/);
  assert.deepEqual(parseBootstrapArgs(['--ref', 'abcdefghijklmnopqrst']), {
    ref: 'abcdefghijklmnopqrst',
    allowUnlisted: false,
    help: false,
  });
  assert.equal(
    sanitizeSecretError(new Error('Failed with sb_secret_123456 and myPass999999!'), [
      'sb_secret_123456',
      'myPass999999!',
    ]),
    'Failed with [REDACTED] and [REDACTED]',
  );

  execFileSync(process.execPath, [
    '--check',
    path.join(repoRoot, 'scripts', 'dev', 'bootstrap_admin.mjs'),
  ]);
  execFileSync(process.execPath, [
    '--check',
    path.join(repoRoot, 'scripts', 'dev', 'start_admin.mjs'),
  ]);

  // Non-TTY invocation must refuse cleanly without hanging
  assert.throws(
    () =>
      execFileSync(
        process.execPath,
        [
          path.join(repoRoot, 'scripts', 'dev', 'bootstrap_admin.mjs'),
          '--ref',
          'abcdefghijklmnopqrst',
        ],
        { input: '', encoding: 'utf8', stdio: ['pipe', 'pipe', 'pipe'] },
      ),
    (err) => err.status !== 0 && /interactively on a TTY/i.test(String(err.stderr)),
  );
});

test('scripts/dev/bootstrap_admin.mjs verifyTargetRef allows --allow-unlisted or TTY confirmation when staging-allowlist.json is missing', async () => {
  const tmpDir = mkdtempSync(path.join(os.tmpdir(), 'relaysms-allowlist-'));
  try {
    const missingUrl = new URL('./missing-allowlist.json', `file://${tmpDir}/`);
    await verifyTargetRef('abcdefghijklmnopqrst', true, { allowlistUrl: missingUrl });
    await assert.rejects(
      verifyTargetRef('abcdefghijklmnopqrst', false, { allowlistUrl: missingUrl, isTTY: false }),
      /not in scripts\/ops\/staging-allowlist\.json/,
    );
    await verifyTargetRef('abcdefghijklmnopqrst', false, {
      allowlistUrl: missingUrl,
      isTTY: true,
      prompt: async () => 'abcdefghijklmnopqrst',
    });

    const badPath = path.join(tmpDir, 'bad.json');
    writeFileSync(badPath, '{not-json');
    await assert.rejects(
      verifyTargetRef('abcdefghijklmnopqrst', true, { allowlistUrl: new URL(`file://${badPath}`) }),
      SyntaxError,
    );
  } finally {
    rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('RelayAdminApi preserves fcm_configured/has_push_token and accepts ttl_minutes 0 and 525600', async () => {
  const seenInvites = [];
  const api = new RelayAdminApi(
    () => ({ supabaseUrl: 'https://demo.supabase.co', publishableKey: 'sb_publishable_demo' }),
    async (url, init = {}) => {
      const u = String(url);
      if (u.endsWith('/v2/admin/create-invite')) {
        seenInvites.push(JSON.parse(String(init.body)));
        return new Response(JSON.stringify({ invite: 'ef'.repeat(32) }), { status: 200 });
      }
      if (u.endsWith('/v2/admin/registry')) {
        return new Response(
          JSON.stringify({
            fcm_configured: true,
            installations: [
              {
                id: '00'.repeat(16),
                role: 'sender',
                label: 'Pixel',
                revoked: false,
                has_push_token: true,
              },
              {
                id: '11'.repeat(16),
                role: 'receiver',
                label: 'Tablet',
                revoked: false,
                has_push_token: false,
              },
            ],
            routes: [],
          }),
          { status: 200 },
        );
      }
      return new Response('{}', { status: 404 });
    },
  );

  const aal2 = makeJwt('aal2');
  assert.equal(
    await api.createInvite(aal2, { role: 'sender', label: 'Pixel', ttl_minutes: 0 }),
    'ef'.repeat(32),
  );
  assert.equal(
    await api.createInvite(aal2, { role: 'receiver', label: 'Tablet', ttl_minutes: 525600 }),
    'ef'.repeat(32),
  );
  assert.deepEqual(
    seenInvites.map((x) => x.ttl_minutes),
    [0, 525600],
  );

  const reg = await api.fetchRegistry(aal2);
  assert.equal(reg.fcm_configured, true);
  assert.equal(reg.installations[0].has_push_token, true);
  assert.equal(reg.installations[1].has_push_token, false);
});

test('runIntegrationDiagnostics and checkIntegrationStatus report Edge health, CORS, Auth, Admin MFA, FCM secrets, and device push readiness', async () => {
  const config = {
    supabaseUrl: 'https://abcdefghijklmnopqrst.supabase.co',
    publishableKey: 'sb_publishable_demo_key_1234',
  };

  // 1. Signed-out check: Edge & Auth OK (with signup warning), admin/FCM/push pending
  const signedOutReport = await runIntegrationDiagnostics({
    config,
    fetchImpl: async (url, init = {}) => {
      const u = String(url);
      if (u.endsWith('/functions/v1/relay/health')) {
        return new Response(JSON.stringify({ ok: true }), { status: 200 });
      }
      if (u.endsWith('/auth/v1/settings')) {
        assert.equal(init.headers?.apikey, config.publishableKey);
        return new Response(JSON.stringify({ disable_signup: false }), { status: 200 });
      }
      throw new Error(`Unexpected call ${u}`);
    },
  });
  assert.equal(signedOutReport.edgeReachable, true);
  assert.equal(signedOutReport.corsOk, true);
  assert.equal(signedOutReport.authReachable, true);
  assert.equal(signedOutReport.emailSignupDisabled, false);
  assert.equal(signedOutReport.adminVerified, null);
  assert.equal(signedOutReport.fcmConfigured, null);
  assert.equal(signedOutReport.checks.find((c) => c.id === 'edge_health')?.status, 'pass');
  assert.equal(signedOutReport.checks.find((c) => c.id === 'auth_settings')?.status, 'warn');
  assert.equal(signedOutReport.checks.find((c) => c.id === 'admin_access')?.status, 'pending');

  // 2. Signed-in check with FCM configured & mixed device tokens
  const api = new RelayAdminApi(
    () => config,
    async (url) => {
      const u = String(url);
      if (u.endsWith('/functions/v1/relay/health')) {
        return new Response(JSON.stringify({ ok: true }), { status: 200 });
      }
      if (u.endsWith('/auth/v1/settings')) {
        return new Response(JSON.stringify({ disable_signup: true }), { status: 200 });
      }
      if (u.endsWith('/functions/v1/relay/v2/admin/registry')) {
        return new Response(
          JSON.stringify({
            fcm_configured: false,
            installations: [
              {
                id: '00'.repeat(16),
                role: 'sender',
                label: 'S1',
                revoked: false,
                has_push_token: true,
              },
              {
                id: '11'.repeat(16),
                role: 'receiver',
                label: 'R1',
                revoked: false,
                has_push_token: false,
              },
            ],
            routes: [],
          }),
          { status: 200 },
        );
      }
      return new Response('{}', { status: 404 });
    },
  );
  const signedInReport = await api.checkIntegrationStatus(makeJwt('aal2'));
  assert.equal(signedInReport.adminVerified, true);
  assert.equal(signedInReport.fcmConfigured, false);
  assert.equal(signedInReport.totalDevices, 2);
  assert.equal(signedInReport.pushReadyDevices, 1);
  assert.equal(signedInReport.checks.find((c) => c.id === 'auth_settings')?.status, 'pass');
  assert.equal(signedInReport.checks.find((c) => c.id === 'admin_access')?.status, 'pass');
  assert.equal(signedInReport.checks.find((c) => c.id === 'fcm_secrets')?.status, 'warn');
  assert.equal(signedInReport.checks.find((c) => c.id === 'device_push')?.status, 'warn');

  // 3. CORS blocked on /health & 403 on admin registry
  const corsFailReport = await runIntegrationDiagnostics({
    config,
    aal2Token: makeJwt('aal2'),
    fetchImpl: async (url) => {
      const u = String(url);
      if (u.endsWith('/functions/v1/relay/health')) {
        throw new TypeError('CORS blocked');
      }
      if (u.endsWith('/auth/v1/settings')) {
        return new Response(JSON.stringify({ disable_signup: true }), { status: 200 });
      }
      return new Response(JSON.stringify({ error: 'request_failed' }), { status: 403 });
    },
  });
  assert.equal(corsFailReport.edgeReachable, false);
  assert.equal(corsFailReport.corsOk, false);
  assert.equal(corsFailReport.adminVerified, false);
  assert.equal(corsFailReport.checks.find((c) => c.id === 'edge_health')?.status, 'fail');
  assert.equal(corsFailReport.checks.find((c) => c.id === 'admin_access')?.status, 'fail');
});

test('scripts/dev/setup_wizard.mjs parses CLI flags, rejects secrets/invalid origins/refs, and guards main execution', () => {
  assert.equal(
    isMainModule(import.meta.url, path.join(repoRoot, 'scripts', 'dev', 'setup_wizard.mjs')),
    false,
  );

  assert.deepEqual(parseSetupArgs([]), {
    ref: null,
    origin: null,
    allowUnlisted: false,
    help: false,
  });

  assert.deepEqual(
    parseSetupArgs([
      '--ref',
      'abcdefghijklmnopqrst',
      '--origin',
      'https://alice.github.io/',
      '--allow-unlisted',
    ]),
    {
      ref: 'abcdefghijklmnopqrst',
      origin: 'https://alice.github.io',
      allowUnlisted: true,
      help: false,
    },
  );

  assert.deepEqual(
    parseSetupArgs(['--ref=abcdefghijklmnopqrst', '--origin=https://127.0.0.1:4173', '--help']),
    {
      ref: 'abcdefghijklmnopqrst',
      origin: 'https://127.0.0.1:4173',
      allowUnlisted: false,
      help: true,
    },
  );

  assert.equal(validateHttpsOrigin('https://alice.github.io/'), 'https://alice.github.io');
  assert.equal(validateHttpsOrigin('https://127.0.0.1:4173'), 'https://127.0.0.1:4173');
  assert.equal(validateHttpsOrigin('http://alice.github.io'), null);
  assert.equal(validateHttpsOrigin('https://alice.github.io/relay-sms/admin/'), null);
  assert.equal(validateHttpsOrigin('https://alice.github.io/?x=1'), null);
  assert.equal(validateHttpsOrigin('https://user:pass@alice.github.io'), null);

  assert.throws(() => parseSetupArgs(['--password', 'supersecret123']), /Refusing --password/);
  assert.throws(() => parseSetupArgs(['--password=supersecret123']), /Refusing --password/);
  assert.throws(() => parseSetupArgs(['--db-password', 'dbsecret123']), /Refusing/);
  assert.throws(() => parseSetupArgs(['--secret-key', 'sb_secret_nope']), /Refusing/);
  assert.throws(() => parseSetupArgs(['--ref', 'bad-ref']), /20 lowercase alphanumeric/i);
  assert.throws(() => parseSetupArgs(['--ref']), /Missing value for --ref/i);
  assert.throws(() => parseSetupArgs(['--origin', 'http://alice.github.io']), /HTTPS origin/i);
  assert.throws(
    () => parseSetupArgs(['--origin', 'https://alice.github.io/admin']),
    /HTTPS origin/i,
  );
  assert.throws(() => parseSetupArgs(['--unknown-flag']), /Unknown argument/);

  execFileSync(process.execPath, [
    '--check',
    path.join(repoRoot, 'scripts', 'dev', 'setup_wizard.mjs'),
  ]);

  assert.throws(
    () =>
      execFileSync(
        process.execPath,
        [
          path.join(repoRoot, 'scripts', 'dev', 'setup_wizard.mjs'),
          '--ref',
          'abcdefghijklmnopqrst',
          '--origin',
          'https://alice.github.io',
        ],
        { input: '', encoding: 'utf8', stdio: ['pipe', 'pipe', 'pipe'] },
      ),
    (err) => err.status !== 0 && /interactively on a TTY/i.test(String(err.stderr)),
  );
});

test('scripts/dev/setup_wizard.mjs extracts unified and legacy google-services.json configs safely', () => {
  const unifiedJson = JSON.stringify({
    project_info: { project_id: 'relay-unified-proj', project_number: '123456789012' },
    client: [
      {
        client_info: {
          mobilesdk_app_id: '1:123456789012:android:1111222233334444',
          android_client_info: { package_name: 'in.relaysms.v2' },
        },
        api_key: [{ current_key: 'AIzaSyExampleUnifiedKey12' }],
      },
    ],
  });

  assert.deepEqual(extractGoogleServicesConfig(unifiedJson), {
    projectId: 'relay-unified-proj',
    senderId: '123456789012',
    apiKey: 'AIzaSyExampleUnifiedKey12',
    appId: '1:123456789012:android:1111222233334444',
  });

  const legacyDualJson = JSON.stringify({
    project_info: { project_id: 'relay-legacy-proj', project_number: '998877665544' },
    client: [
      {
        client_info: {
          mobilesdk_app_id: '1:998877665544:android:aaaa1111bbbb2222',
          android_client_info: { package_name: 'in.relaysms.v2.receiver' },
        },
        api_key: [{ current_key: 'AIzaSyExampleLegacyKey123' }],
      },
      {
        client_info: {
          mobilesdk_app_id: '1:998877665544:android:cccc3333dddd4444',
          android_client_info: { package_name: 'in.relaysms.v2.sender' },
        },
        api_key: [{ current_key: 'AIzaSyExampleLegacyKey123' }],
      },
    ],
  });

  assert.deepEqual(extractGoogleServicesConfig(legacyDualJson), {
    projectId: 'relay-legacy-proj',
    senderId: '998877665544',
    apiKey: 'AIzaSyExampleLegacyKey123',
    senderAppId: '1:998877665544:android:cccc3333dddd4444',
    receiverAppId: '1:998877665544:android:aaaa1111bbbb2222',
  });

  const fallbackJson = JSON.stringify({
    project_info: { project_id: 'relay-fallback-proj', project_number: '554433221100' },
    client: [
      {
        client_info: {
          mobilesdk_app_id: '1:554433221100:android:5555666677778888',
          android_client_info: { package_name: 'com.custom.relaysms' },
        },
        api_key: [{ current_key: 'AIzaSyExampleFallbackKey1' }],
      },
    ],
  });

  assert.deepEqual(extractGoogleServicesConfig(fallbackJson), {
    projectId: 'relay-fallback-proj',
    senderId: '554433221100',
    apiKey: 'AIzaSyExampleFallbackKey1',
    appId: '1:554433221100:android:5555666677778888',
  });

  assert.throws(
    () => extractGoogleServicesConfig('{"project_info":{}}'),
    /Invalid google-services\.json/i,
  );
  assert.throws(
    () =>
      extractGoogleServicesConfig(
        JSON.stringify({
          project_info: { project_id: 'p', project_number: '1234' },
          client: [
            {
              client_info: { mobilesdk_app_id: '1:1234:android:abcd' },
              api_key: [{ current_key: 'sb_secret_oops123' }],
            },
          ],
        }),
      ),
    /secret/i,
  );
});

test('scripts/dev/setup_wizard.mjs parses FCM service account into 0600 temp env-file and scrubs secrets from errors', async () => {
  const beginHeader = ['-----BEGIN', 'PRIVATE', 'KEY-----'].join(' ');
  const endHeader = ['-----END', 'PRIVATE', 'KEY-----'].join(' ');
  const fakePem = `${beginHeader}\nMIIEvAIBADANBgkqhkiG9w0BAQEFAASCBKY=\n${endHeader}\n`;
  const saJson = JSON.stringify({
    type: 'service_account',
    project_id: 'relay-fcm-proj',
    client_email: 'firebase-adminsdk@relay-fcm-proj.iam.gserviceaccount.com',
    private_key: fakePem,
  });

  const fcm = parseFcmServiceAccountJson(saJson);
  assert.deepEqual(fcm, {
    projectId: 'relay-fcm-proj',
    clientEmail: 'firebase-adminsdk@relay-fcm-proj.iam.gserviceaccount.com',
    privateKey: fakePem,
  });

  const envPayload = buildSecretsEnvFilePayload({
    adminOrigin: 'https://alice.github.io',
    fcm,
  });
  assert(envPayload.includes('ADMIN_ORIGIN=https://alice.github.io\n'));
  assert(envPayload.includes('FCM_PROJECT_ID=relay-fcm-proj\n'));
  assert(
    envPayload.includes(
      'FCM_CLIENT_EMAIL=firebase-adminsdk@relay-fcm-proj.iam.gserviceaccount.com\n',
    ),
  );
  assert(
    envPayload.includes(
      `FCM_PRIVATE_KEY="${beginHeader}\\nMIIEvAIBADANBgkqhkiG9w0BAQEFAASCBKY=\\n${endHeader}\\n"`,
    ),
  );

  let capturedPath = '';
  let capturedContent = '';
  let capturedMode = 0;
  await withTempSecretEnvFile(envPayload, async (filePath) => {
    capturedPath = filePath;
    capturedMode = statSync(filePath).mode & 0o777;
    capturedContent = readFileSync(filePath, 'utf8');
  });
  assert.equal(capturedMode, 0o600);
  assert.equal(capturedContent, envPayload);
  assert.throws(() => statSync(capturedPath), { code: 'ENOENT' });

  let failedPath = '';
  await assert.rejects(
    withTempSecretEnvFile(envPayload, async (filePath) => {
      failedPath = filePath;
      throw new Error('simulated cli failure');
    }),
    /simulated cli failure/,
  );
  assert.throws(() => statSync(failedPath), { code: 'ENOENT' });

  const escapedPem = fakePem.replace(/\n/g, '\\n');
  const scrubbed = sanitizeWizardError(
    new Error(`CLI failed with ${fakePem} and ${escapedPem} and sb_secret_abc12345`),
    [fakePem, 'sb_secret_abc12345'],
  );
  assert(!scrubbed.includes('MIIEvAIBADANBgkqhkiG9w0BAQEFAASCBKY='));
  assert(!scrubbed.includes('sb_secret_abc12345'));
  assert(scrubbed.includes('[REDACTED]'));
});

test('scripts/dev/setup_wizard.mjs builds #c= setup URLs that round-trip cleanly through admin parseConfigFromUrlHash', () => {
  const url = buildAdminConfigHashUrl({
    origin: 'https://alice.github.io',
    supabaseUrl: 'https://abcdefghijklmnopqrst.supabase.co',
    publishableKey: 'sb_publishable_demo_public_key_12345',
    firebase: {
      projectId: 'relay-unified-proj',
      senderId: '123456789012',
      apiKey: 'AIzaSyExampleUnifiedKey12',
      appId: '1:123456789012:android:1111222233334444',
    },
  });
  assert(url.startsWith('https://alice.github.io/relay-sms/admin/#c='));

  const parsedHash = parseConfigFromUrlHash(new URL(url).hash);
  assert(parsedHash);
  assert.equal(parsedHash.supabaseUrl, 'https://abcdefghijklmnopqrst.supabase.co');
  assert.equal(parsedHash.publishableKey, 'sb_publishable_demo_public_key_12345');
  assert.equal(parsedHash.relayUrl, 'https://abcdefghijklmnopqrst.supabase.co/functions/v1/relay/');
  assert.equal(parsedHash.firebase?.projectId, 'relay-unified-proj');
  assert.equal(parsedHash.firebase?.senderId, '123456789012');
  assert.equal(parsedHash.firebase?.apiKey, 'AIzaSyExampleUnifiedKey12');
  assert.equal(parsedHash.firebase?.appId, '1:123456789012:android:1111222233334444');

  const localUrl = buildAdminConfigHashUrl({
    origin: 'https://127.0.0.1:4173',
    supabaseUrl: 'https://abcdefghijklmnopqrst.supabase.co',
    publishableKey: 'sb_publishable_demo_public_key_12345',
  });
  assert(localUrl.startsWith('https://127.0.0.1:4173/#c='));
  const parsedLocal = parseConfigFromUrlHash(new URL(localUrl).hash);
  assert.equal(parsedLocal?.supabaseUrl, 'https://abcdefghijklmnopqrst.supabase.co');
  assert.equal(parsedLocal?.firebase, undefined);

  assert.throws(
    () =>
      buildAdminConfigHashUrl({
        origin: 'https://alice.github.io',
        supabaseUrl: 'https://abcdefghijklmnopqrst.supabase.co',
        publishableKey: 'sb_secret_must_never_be_in_hash',
      }),
    /secret/i,
  );
});

test('scripts/dev/setup_wizard.mjs filters Windows where shims for .exe and falls back to npx cache', () => {
  assert.equal(
    selectResolvedCliBinary(['C:\\npm\\supabase', 'C:\\npm\\supabase.cmd'], 'win32'),
    null,
  );
  assert.equal(
    selectResolvedCliBinary(
      ['C:\\npm\\supabase', 'C:\\npm\\supabase.cmd', 'C:\\tools\\Supabase.EXE'],
      'win32',
    ),
    'C:\\tools\\Supabase.EXE',
  );
  assert.equal(
    selectResolvedCliBinary(['/usr/local/bin/supabase', '/usr/bin/supabase'], 'linux'),
    '/usr/local/bin/supabase',
  );

  const tmpLocalAppData = mkdtempSync(path.join(os.tmpdir(), 'relaysms-wincli-'));
  try {
    const exeDir = path.join(
      tmpLocalAppData,
      'npm-cache',
      '_npx',
      'hash123',
      'node_modules',
      '@supabase',
      'cli-win32-x64',
      'bin',
    );
    const exePath = path.join(exeDir, 'supabase.exe');
    mkdirSync(exeDir, { recursive: true });
    writeFileSync(exePath, '');

    const resolved = resolveSupabaseCli(
      { LOCALAPPDATA: tmpLocalAppData },
      {
        platform: 'win32',
        arch: 'x64',
        execFileSyncImpl: (cmd) => {
          if (cmd === 'where') {
            return 'C:\\Users\\dev\\AppData\\Roaming\\npm\\supabase\r\nC:\\Users\\dev\\AppData\\Roaming\\npm\\supabase.cmd\r\n';
          }
          throw new Error('not found');
        },
      },
    );
    assert.equal(resolved, exePath);
  } finally {
    rmSync(tmpLocalAppData, { recursive: true, force: true });
  }
});

test('scripts/e2e/t2_synthetic_sender.mjs exact UI node matching avoids R.string.feed_empty and duration substring collisions', () => {
  assert.equal(
    isT2MainModule(
      import.meta.url,
      path.join(repoRoot, 'scripts', 'e2e', 't2_synthetic_sender.mjs'),
    ),
    false,
  );

  const feedEmptyXml = [
    '<hierarchy rotation="0">',
    '  <node index="0" text="Relayed SMS Feed" bounds="[48,220][520,290]" />',
    '  <node index="1" text="No relayed SMS yet. Open a timed window or enable Always On on the Windows tab to receive incoming texts from your paired Sender phone." bounds="[48,340][1032,540]" />',
    '  <node index="2" text="15 min" bounds="[48,600][260,700]" />',
    '  <node index="3" text="5 min" bounds="[280,600][460,700]" />',
    '  <node index="4" text="Feed" bounds="[0,2100][270,2250]" />',
    '  <node index="5" text="Windows" bounds="[270,2100][540,2250]" />',
    '  <node index="6" text="Pair" bounds="[540,2100][810,2250]" />',
    '  <node index="7" text="Status" bounds="[810,2100][1080,2250]" />',
    '</hierarchy>',
  ].join('\n');

  // Exact tab labels must resolve to bottom NavigationBar nodes, never feed_empty or feed_title prose
  assert.deepEqual(findUiNodeBounds(feedEmptyXml, 'Feed', { exact: true }), [135, 2175]);
  assert.deepEqual(findUiNodeBounds(feedEmptyXml, 'Windows', { exact: true }), [405, 2175]);
  assert.deepEqual(findUiNodeBounds(feedEmptyXml, 'Pair', { exact: true }), [675, 2175]);
  assert.deepEqual(findUiNodeBounds(feedEmptyXml, 'Status', { exact: true }), [945, 2175]);

  // Exact duration matching must select "5 min", never "15 min"
  assert.deepEqual(findUiNodeBounds(feedEmptyXml, '5 min', { exact: true }), [370, 650]);
  assert.deepEqual(findUiNodeBounds(feedEmptyXml, '15 min', { exact: true }), [154, 650]);

  // Confirm substring match without exact: true would have hit feed_empty / feed_title first (proving bug fixed)
  assert.deepEqual(findUiNodeBounds(feedEmptyXml, 'Windows', { exact: false }), [540, 440]);
  assert.deepEqual(findUiNodeBounds(feedEmptyXml, 'Pair', { exact: false }), [540, 440]);
  assert.deepEqual(findUiNodeBounds(feedEmptyXml, 'Feed', { exact: false }), [284, 255]);
});

test('scripts/e2e/t2_synthetic_sender.mjs extracts EditText text by resource-id for Build.MODEL clearing', () => {
  const setupXml = [
    '<hierarchy rotation="0">',
    '  <node index="0" resource-id="in.relaysms.v2:id/relay_device_name_layout" text="" bounds="[60,800][1020,960]" />',
    '  <node index="1" resource-id="in.relaysms.v2:id/relay_device_name_input" text="sdk_gphone64_x86_64" hint="Device Name" bounds="[60,820][1020,950]" />',
    '</hierarchy>',
  ].join('\n');

  const pattern = /resource-id="in\.relaysms\.v2:id\/relay_device_name_input"/;
  assert.equal(findUiNodeText(setupXml, pattern), 'sdk_gphone64_x86_64');
  assert.deepEqual(findUiNodeBounds(setupXml, pattern), [540, 885]);
});

test('scripts/e2e/t2_synthetic_sender.mjs parses Firebase flags, env fallbacks, and google-services.json cleanly', () => {
  const tmpDir = mkdtempSync(path.join(os.tmpdir(), 't2-fb-test-'));
  try {
    const gsPath = path.join(tmpDir, 'google-services.json');
    writeFileSync(
      gsPath,
      JSON.stringify({
        project_info: { project_id: 'relay-t2-demo', project_number: '1234567890' },
        client: [
          {
            client_info: {
              mobilesdk_app_id: '1:1234567890:android:abcdef0123456789',
              android_client_info: { package_name: 'in.relaysms.v2' },
            },
            api_key: [{ current_key: 'firebase_test_key_00000000' }],
          },
        ],
      }),
    );

    const parsed = parseT2Args(['--ref', 'abcdefghijklmnopqrst', '--google-services', gsPath]);
    assert.equal(parsed.ref, 'abcdefghijklmnopqrst');
    assert.equal(parsed.googleServices, gsPath);

    assert.deepEqual(resolveT2FirebaseConfig(parsed, {}, tmpDir), {
      apiKey: 'firebase_test_key_00000000',
      appId: '1:1234567890:android:abcdef0123456789',
      senderId: '1234567890',
      projectId: 'relay-t2-demo',
    });

    assert.equal(resolveT2FirebaseConfig({}, {}, path.join(tmpDir, 'empty')), null);
    assert.throws(
      () =>
        resolveT2FirebaseConfig(
          {},
          { FIREBASE_PROJECT_ID: 'only-one-field' },
          path.join(tmpDir, 'empty'),
        ),
      /Incomplete Firebase configuration/,
    );
  } finally {
    rmSync(tmpDir, { recursive: true, force: true });
  }
});
