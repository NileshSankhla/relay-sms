import test from 'node:test';
import assert from 'node:assert/strict';
import { loadAdminModules } from './_load_src.mjs';

const loaded = await loadAdminModules(['session', 'logic', 'strings']);
const { AdminSessionStore, IDLE_TIMEOUT_MS, parseJwtClaims } = loaded.mods.session;
const {
  classifyRoute,
  formatCountdownMs,
  formatHexGroups,
  formatTimestamp,
  getActiveRoutesForReceiver,
  isValidTotpCode,
  validateHttpsProjectUrl,
  validateInviteInput,
} = loaded.mods.logic;
const { STRINGS } = loaded.mods.strings;

test.after(() => loaded.cleanup());

function makeFakeJwt(payload) {
  const b64 = (obj) => Buffer.from(JSON.stringify(obj), 'utf8').toString('base64url');
  return `${b64({ alg: 'ES256', typ: 'JWT' })}.${b64(payload)}.sig`;
}

test('parseJwtClaims decodes sub, aal, exp, email cleanly and rejects malformed tokens', () => {
  const jwt = makeFakeJwt({
    sub: '11111111-2222-4333-8444-555555555555',
    aal: 'aal2',
    exp: 1900000000,
    email: 'admin@example.com',
  });
  const claims = parseJwtClaims(jwt);
  assert.deepEqual(claims, {
    sub: '11111111-2222-4333-8444-555555555555',
    aal: 'aal2',
    exp: 1900000000,
    email: 'admin@example.com',
  });
  assert.equal(parseJwtClaims('not-a-jwt'), null);
  assert.equal(parseJwtClaims('a.b'), null);
  assert.equal(parseJwtClaims(makeFakeJwt({ sub: '', exp: 100 })), null);
});

test('AdminSessionStore keeps state in RAM only, enforces aal2, clears on signout, and tracks 10m idle timeout + exp', () => {
  let nowMs = 1_700_000_000_000;
  const store = new AdminSessionStore(() => nowMs);

  assert.equal(IDLE_TIMEOUT_MS, 600_000);
  assert.equal(store.getStage(), 'signed_out');
  assert.equal(store.checkExpiration(), null);

  const aal1Jwt = makeFakeJwt({
    sub: '11111111-2222-4333-8444-555555555555',
    aal: 'aal1',
    exp: Math.floor((nowMs + 3_600_000) / 1000),
    email: 'admin@example.com',
  });
  const aal1Claims = parseJwtClaims(aal1Jwt);

  assert.throws(() => store.completeAuthentication(aal1Jwt, aal1Claims), /aal2/);

  store.beginMfaEnroll(aal1Jwt, aal1Claims, {
    factorId: 'factor-1',
    secret: 'SECRETBASE32',
    uri: 'otpauth://totp/Test?secret=SECRETBASE32',
  });
  assert.equal(store.getStage(), 'mfa_enroll');
  assert.equal(store.getEnrollment().secret, 'SECRETBASE32');

  const aal2Jwt = makeFakeJwt({
    sub: '11111111-2222-4333-8444-555555555555',
    aal: 'aal2',
    exp: Math.floor((nowMs + 1_800_000) / 1000),
    email: 'admin@example.com',
  });
  const aal2Claims = parseJwtClaims(aal2Jwt);
  store.completeAuthentication(aal2Jwt, aal2Claims);
  assert.equal(store.getStage(), 'authenticated');
  assert.equal(store.getEnrollment(), null, 'Enrollment secret must be wiped after upgrade to aal2');

  // Invite stored in RAM and cleared cleanly
  store.setIssuedInvite({
    invite: 'a'.repeat(64),
    role: 'sender',
    label: 'Dad Phone',
    ttlMinutes: 60,
    issuedAtMs: nowMs,
  });
  assert.equal(store.getIssuedInvite().invite, 'a'.repeat(64));
  store.clearIssuedInvite();
  assert.equal(store.getIssuedInvite(), null);

  // Idle timeout checks
  nowMs += 599_999;
  assert.equal(store.checkExpiration(), null);
  assert.equal(store.getRemainingIdleMs(), 1);
  store.touchActivity();
  assert.equal(store.getRemainingIdleMs(), 600_000);

  nowMs += 600_000;
  assert.equal(store.checkExpiration(), 'idle');

  // Token expiry check takes effect when not idle
  store.touchActivity();
  nowMs += 1_200_000; // past exp (1_800_000 total from start)
  store.touchActivity();
  assert.equal(store.checkExpiration(), 'token_expired');

  // Clear wipes all data
  store.setIssuedInvite({
    invite: 'b'.repeat(64),
    role: 'receiver',
    label: 'Mom Phone',
    ttlMinutes: 15,
    issuedAtMs: nowMs,
  });
  store.clearSession();
  assert.equal(store.getStage(), 'signed_out');
  assert.equal(store.getAccessToken(), null);
  assert.equal(store.getIssuedInvite(), null);
  assert.deepEqual(store.getInstallations(), []);
});

test('validateInviteInput enforces 1..32 Unicode code points, no control chars, and integer TTL 1..1440', () => {
  assert.deepEqual(validateInviteInput('sender', '  Phone 1  ', '1440'), {
    ok: true,
    role: 'sender',
    label: 'Phone 1',
    ttlMinutes: 1440,
  });
  assert.equal(validateInviteInput('receiver', 'a'.repeat(32), 1).ok, true);
  assert.equal(validateInviteInput('receiver', 'a'.repeat(33), 1).ok, false);
  assert.equal(validateInviteInput('receiver', '   ', 1).ok, false);
  assert.equal(validateInviteInput('sender', 'bad\nlabel', 10).ok, false);
  assert.equal(validateInviteInput('sender', 'ok', 0).ok, false);
  assert.equal(validateInviteInput('sender', 'ok', 1441).ok, false);
  assert.equal(validateInviteInput('sender', 'ok', '12.5').ok, false);
  assert.equal(validateInviteInput('other', 'ok', 10).ok, false);
});

test('classifyRoute detects active, ready, awaiting_peer, mismatch, revoked_peer, and inactive states', () => {
  const s1 = '00'.repeat(16);
  const r1 = '11'.repeat(16);
  const r2 = '22'.repeat(16);
  const installations = new Map([
    [s1, { id: s1, role: 'sender', label: 'S1', revoked: false }],
    [r1, { id: r1, role: 'receiver', label: 'R1', revoked: false }],
    [r2, { id: r2, role: 'receiver', label: 'R2', revoked: true }],
  ]);
  const nonce = 'aa'.repeat(32);
  const fpS = 'bb'.repeat(16);
  const fpR = 'cc'.repeat(16);

  const ready = classifyRoute(
    {
      sender: s1,
      receiver: r1,
      active: false,
      sender_confirmation: { nonce_hash: nonce, self_fp: fpS, peer_fp: fpR },
      receiver_confirmation: { nonce_hash: nonce, self_fp: fpR, peer_fp: fpS },
    },
    installations,
  );
  assert.equal(ready.status, 'ready');
  assert.equal(ready.canApprove, true);
  assert.equal(ready.canUnpair, true);

  const mismatch = classifyRoute(
    {
      sender: s1,
      receiver: r1,
      active: false,
      sender_confirmation: { nonce_hash: nonce, self_fp: fpS, peer_fp: fpR },
      receiver_confirmation: { nonce_hash: 'dd'.repeat(32), self_fp: fpR, peer_fp: fpS },
    },
    installations,
  );
  assert.equal(mismatch.status, 'mismatch');
  assert.equal(mismatch.canApprove, false);

  const awaiting = classifyRoute(
    {
      sender: s1,
      receiver: r1,
      active: false,
      sender_confirmation: { nonce_hash: nonce, self_fp: fpS, peer_fp: fpR },
      receiver_confirmation: null,
    },
    installations,
  );
  assert.equal(awaiting.status, 'awaiting_peer');
  assert.equal(awaiting.canApprove, false);

  const active = classifyRoute(
    {
      sender: s1,
      receiver: r1,
      active: true,
      sender_confirmation: { nonce_hash: nonce, self_fp: fpS, peer_fp: fpR },
      receiver_confirmation: { nonce_hash: nonce, self_fp: fpR, peer_fp: fpS },
    },
    installations,
  );
  assert.equal(active.status, 'active');
  assert.equal(active.canCloseWindow, true);

  const revoked = classifyRoute(
    {
      sender: s1,
      receiver: r2,
      active: false,
      sender_confirmation: null,
      receiver_confirmation: null,
    },
    installations,
  );
  assert.equal(revoked.status, 'revoked_peer');

  const activeRoutesForR1 = getActiveRoutesForReceiver(r1, [
    { sender: s1, receiver: r1, active: true, sender_confirmation: null, receiver_confirmation: null },
    { sender: '33'.repeat(16), receiver: r1, active: false, sender_confirmation: null, receiver_confirmation: null },
    { sender: s1, receiver: r2, active: true, sender_confirmation: null, receiver_confirmation: null },
  ]);
  assert.equal(activeRoutesForR1.length, 1);
  assert.equal(activeRoutesForR1[0].sender, s1);
});

test('formatting and URL/TOTP validation helpers', () => {
  assert.equal(formatTimestamp(null), STRINGS.devices.lastSeenNotTracked);
  assert.equal(formatTimestamp(undefined), STRINGS.devices.lastSeenNotTracked);
  assert.notEqual(formatTimestamp(1_700_000_000_000), STRINGS.devices.lastSeenNotTracked);
  assert.equal(formatCountdownMs(599_001), '10:00');
  assert.equal(formatCountdownMs(65_000), '1:05');
  assert.equal(formatHexGroups('aabbccdd'), 'aabb ccdd');
  assert.equal(isValidTotpCode('123456'), true);
  assert.equal(isValidTotpCode('12345'), false);
  assert.equal(validateHttpsProjectUrl('https://demo.supabase.co/'), 'https://demo.supabase.co');
  assert.equal(validateHttpsProjectUrl('http://demo.supabase.co'), null);
  assert.equal(validateHttpsProjectUrl('https://demo.supabase.co?x=1'), null);
});
