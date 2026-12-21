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

  assert.equal(
    parseConfigFromUrlHash('#access_token=abc&supabaseUrl=https://demo.supabase.co'),
    null,
  );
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

test('parseGoogleServicesJson and buildSetupBundle support unified in.relaysms.v2 appId and first-Android-client fallback', () => {
  const unifiedGs = JSON.stringify({
    project_info: { project_id: 'unified-proj-1', project_number: '112233445566' },
    client: [
      {
        client_info: {
          mobilesdk_app_id: '1:112233445566:android:9999888877776666',
          android_client_info: { package_name: 'in.relaysms.v2' },
        },
        api_key: [{ current_key: 'AIzaSyUnifiedPublicKey123456' }],
      },
    ],
  });
  const fb = parseGoogleServicesJson(unifiedGs);
  assert.equal(fb.projectId, 'unified-proj-1');
  assert.equal(fb.senderId, '112233445566');
  assert.equal(fb.apiKey, 'AIzaSyUnifiedPublicKey123456');
  assert.equal(fb.appId, '1:112233445566:android:9999888877776666');

  const cfg = sanitizePublicRuntimeConfig({
    supabaseUrl: 'https://demo.supabase.co',
    publishableKey: 'sb_publishable_demo_public_key_12345',
    firebase: fb,
  });
  assert(cfg);
  assert.equal(cfg.firebase?.appId, '1:112233445566:android:9999888877776666');
  assert.equal(hasFirebaseForRole(cfg, 'sender'), true);
  assert.equal(hasFirebaseForRole(cfg, 'receiver'), true);

  const senderBundle = buildSetupBundle(cfg, 'sender', 'ab'.repeat(32));
  const receiverBundle = buildSetupBundle(cfg, 'receiver', 'cd'.repeat(32));
  assert(senderBundle && receiverBundle);
  assert.equal(JSON.parse(senderBundle.json).firebaseAppId, fb.appId);
  assert.equal(JSON.parse(receiverBundle.json).firebaseAppId, fb.appId);

  const b64u = Buffer.from(JSON.stringify(cfg), 'utf8').toString('base64url');
  const fromHash = parseConfigFromUrlHash(`#c=${b64u}`);
  assert.equal(fromHash?.firebase?.appId, fb.appId);

  const customClientGs = JSON.stringify({
    project_info: { project_id: 'custom-proj', project_number: '554433221100' },
    client: [
      {
        client_info: {
          mobilesdk_app_id: '1:554433221100:android:1212343456567878',
          android_client_info: { package_name: 'com.custom.relaysms' },
        },
        api_key: [{ current_key: 'AIzaSyFallbackClientKey12345' }],
      },
    ],
  });
  const fallbackFb = parseGoogleServicesJson(customClientGs);
  assert.equal(fallbackFb.appId, '1:554433221100:android:1212343456567878');

  assert.equal(
    sanitizePublicRuntimeConfig({
      supabaseUrl: 'https://demo.supabase.co',
      publishableKey: 'sb_publishable_demo_public_key_12345',
      firebase: {
        projectId: 'p',
        senderId: '123456',
        apiKey: 'AIzaSyDemoPublicApiKey123456',
        appId: 'sb_secret_oops',
      },
    }),
    null,
  );
});

test('buildSetupBundle encodes compound role=both payload into one Setup QR and link and rejects invalid pairs', () => {
  const cfg = sanitizePublicRuntimeConfig({
    supabaseUrl: 'https://demo.supabase.co',
    publishableKey: 'sb_publishable_demo_public_key_12345',
    firebase: {
      projectId: 'unified-proj-1',
      senderId: '112233445566',
      apiKey: 'AIzaSyUnifiedPublicKey123456',
      appId: '1:112233445566:android:9999888877776666',
      senderAppId: '',
      receiverAppId: '',
    },
  });
  assert(cfg);
  assert.equal(hasFirebaseForRole(cfg, 'both'), true);

  const sender = 'a'.repeat(64);
  const receiver = 'b'.repeat(64);
  const bothBundle = buildSetupBundle(cfg, 'both', {
    sender: sender.toUpperCase(),
    receiver,
  });
  assert(bothBundle);

  const parsed = JSON.parse(bothBundle.json);
  assert.equal(parsed.v, 1);
  assert.equal(parsed.role, 'both');
  assert.equal(parsed.relayUrl, 'https://demo.supabase.co/functions/v1/relay/');
  assert.equal(parsed.supabaseUrl, 'https://demo.supabase.co');
  assert.equal(parsed.supabasePublishableKey, 'sb_publishable_demo_public_key_12345');
  assert.equal(parsed.firebaseApiKey, 'AIzaSyUnifiedPublicKey123456');
  assert.equal(parsed.firebaseAppId, '1:112233445566:android:9999888877776666');
  assert.equal(parsed.firebaseSenderId, '112233445566');
  assert.equal(parsed.firebaseProjectId, 'unified-proj-1');
  assert.equal(parsed.senderInviteToken, sender);
  assert.equal(parsed.receiverInviteToken, receiver);
  assert.equal('inviteToken' in parsed, false);

  assert(bothBundle.uri.startsWith('relaysms://setup#c='));
  const decodedJson = Buffer.from(
    bothBundle.uri.slice('relaysms://setup#c='.length),
    'base64url',
  ).toString('utf8');
  assert.equal(decodedJson, bothBundle.json);

  const qr = encodeQrCode(bothBundle.json);
  assert(qr.version >= 15 && qr.version <= 25);

  assert.equal(buildSetupBundle(cfg, 'both', { sender, receiver: sender }), null);
  assert.equal(buildSetupBundle(cfg, 'both', { sender, receiver: sender.toUpperCase() }), null);
  assert.equal(buildSetupBundle(cfg, 'both', { sender: 'short', receiver }), null);
  assert.equal(buildSetupBundle(cfg, 'both', { sender, receiver: 'z'.repeat(64) }), null);
  assert.equal(buildSetupBundle(cfg, 'both', sender), null);
  assert.equal(buildSetupBundle(cfg, 'sender', { sender, receiver }), null);
});
