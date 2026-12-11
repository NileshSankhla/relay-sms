import test from 'node:test';
import assert from 'node:assert/strict';
import { loadAdminModules } from './_load_src.mjs';

const loaded = await loadAdminModules(['instance_store', 'setup_payload', 'qr']);
const {
  clearSavedPublicConfig,
  loadSavedPublicConfig,
  parseConfigFromUrlHash,
  parseGoogleServicesJson,
  sanitizePublicRuntimeConfig,
  savePublicConfig,
} = loaded.mods.instance_store;
const { buildSetupBundle, hasFirebaseForRole } = loaded.mods.setup_payload;
const { encodeQrCode } = loaded.mods.qr;

test.after(() => loaded.cleanup());

function memoryStorage() {
  const map = new Map();
  return {
    getItem: (k) => (map.has(k) ? map.get(k) : null),
    setItem: (k, v) => map.set(k, String(v)),
    removeItem: (k) => map.delete(k),
  };
}

test('sanitizePublicRuntimeConfig rejects secret fields and persists non-secret public fields only', () => {
  const storage = memoryStorage();
  assert.equal(
    sanitizePublicRuntimeConfig({
      supabaseUrl: 'https://demo.supabase.co',
      publishableKey: 'sb_secret_leaked',
    }),
    null,
  );
  assert.equal(
    sanitizePublicRuntimeConfig({
      supabaseUrl: 'https://demo.supabase.co',
      publishableKey: 'sb_publishable_public_ok_1234',
      access_token: 'secret',
    }),
    null,
  );

  const valid = sanitizePublicRuntimeConfig({
    supabaseUrl: 'https://demo.supabase.co/',
    publishableKey: 'sb_publishable_public_ok_1234',
    firebase: {
      projectId: 'demo-proj',
      senderId: '123456789012',
      apiKey: 'AIzaSyDemoPublicApiKey123456',
      senderAppId: '1:123456789012:android:1111111111111111',
      receiverAppId: '1:123456789012:android:2222222222222222',
    },
  });
  assert(valid);
  assert.equal(valid.supabaseUrl, 'https://demo.supabase.co');
  assert.equal(valid.relayUrl, 'https://demo.supabase.co/functions/v1/relay/');

  savePublicConfig(valid, storage);
  assert.deepEqual(loadSavedPublicConfig(storage), valid);
  clearSavedPublicConfig(storage);
  assert.equal(loadSavedPublicConfig(storage), null);
});

test('parseConfigFromUrlHash decodes base64url JSON and key-value fragments and rejects secrets', () => {
  const payload = {
    supabaseUrl: 'https://demo.supabase.co',
    publishableKey: 'sb_publishable_public_ok_1234',
    firebase: {
      projectId: 'demo-proj',
      senderId: '123456789012',
      apiKey: 'AIzaSyDemoPublicApiKey123456',
      senderAppId: '1:123456789012:android:1111111111111111',
      receiverAppId: '1:123456789012:android:2222222222222222',
    },
  };
  const b64u = Buffer.from(JSON.stringify(payload), 'utf8').toString('base64url');
  const parsedHash = parseConfigFromUrlHash(`#c=${b64u}`);
  assert(parsedHash);
  assert.equal(parsedHash.supabaseUrl, 'https://demo.supabase.co');
  assert.equal(parsedHash.firebase?.projectId, 'demo-proj');

  const kvHash = parseConfigFromUrlHash(
    '#supabaseUrl=https%3A%2F%2Fdemo2.supabase.co&publishableKey=sb_publishable_demo2_123456',
  );
  assert(kvHash);
  assert.equal(kvHash.supabaseUrl, 'https://demo2.supabase.co');

  assert.equal(parseConfigFromUrlHash('#access_token=abc&supabaseUrl=https://demo.supabase.co'), null);
});

test('parseGoogleServicesJson and buildSetupBundle generate valid role-specific Setup QRs and links', () => {
  const gs = JSON.stringify({
    project_info: { project_id: 'demo-proj-99', project_number: '998877665544' },
    client: [
      {
        client_info: {
          mobilesdk_app_id: '1:998877665544:android:aaaa1111bbbb2222',
          android_client_info: { package_name: 'in.relaysms.v2.receiver' },
        },
        api_key: [{ current_key: 'AIzaSyExampleKeyReceiver12345' }],
      },
      {
        client_info: {
          mobilesdk_app_id: '1:998877665544:android:cccc3333dddd4444',
          android_client_info: { package_name: 'in.relaysms.v2.sender' },
        },
        api_key: [{ current_key: 'AIzaSyExampleKeySender123456' }],
      },
    ],
  });
  const fb = parseGoogleServicesJson(gs);
  assert.equal(fb.projectId, 'demo-proj-99');
  assert.equal(fb.senderId, '998877665544');
  assert.equal(fb.receiverAppId, '1:998877665544:android:aaaa1111bbbb2222');
  assert.equal(fb.senderAppId, '1:998877665544:android:cccc3333dddd4444');

  const cfg = {
    supabaseUrl: 'https://demo.supabase.co',
    publishableKey: 'sb_publishable_demo_public_key_12345',
    relayUrl: 'https://demo.supabase.co/functions/v1/relay/',
    firebase: fb,
  };
  assert.equal(hasFirebaseForRole(cfg, 'receiver'), true);
  assert.equal(hasFirebaseForRole(cfg, 'sender'), true);

  const invite = 'cd'.repeat(32);
  const receiverBundle = buildSetupBundle(cfg, 'receiver', invite);
  assert(receiverBundle);
  const parsed = JSON.parse(receiverBundle.json);
  assert.equal(parsed.v, 1);
  assert.equal(parsed.role, 'receiver');
  assert.equal(parsed.firebaseAppId, fb.receiverAppId);
  assert.equal(parsed.inviteToken, invite);
  assert(receiverBundle.uri.startsWith('relaysms://setup#c='));

  const qr = encodeQrCode(receiverBundle.json);
  assert(qr.version >= 15 && qr.version <= 25);
});
