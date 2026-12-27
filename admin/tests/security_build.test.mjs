import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { loadAdminModules } from './_load_src.mjs';

const adminDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const distDir = path.join(adminDir, 'dist');
const srcDir = path.join(adminDir, 'src');

test('package.json pins exact devDependencies with zero runtime dependencies', () => {
  const pkg = JSON.parse(readFileSync(path.join(adminDir, 'package.json'), 'utf8'));
  assert.equal(pkg.dependencies, undefined, 'Runtime dependencies must be omitted/empty');
  assert(pkg.devDependencies && typeof pkg.devDependencies === 'object');
  for (const [name, ver] of Object.entries(pkg.devDependencies)) {
    assert(!/^[\^~><=*]/.test(ver), `Dependency ${name} must be exact pinned, got ${ver}`);
    assert(/^\d+\.\d+\.\d+$/.test(ver), `Dependency ${name} must be x.y.z, got ${ver}`);
  }
  const lock = JSON.parse(readFileSync(path.join(adminDir, 'package-lock.json'), 'utf8'));
  assert.equal(lock.lockfileVersion, 3);
});

test('dist/index.html enforces strict CSP meta, zero inline script/style, and exact SHA-384 SRI', () => {
  const html = readFileSync(path.join(distDir, 'index.html'), 'utf8');
  const appJs = readFileSync(path.join(distDir, 'app.js'));
  const appCss = readFileSync(path.join(distDir, 'app.css'));
  const config = JSON.parse(readFileSync(path.join(distDir, 'config.json'), 'utf8'));

  const expectedJsSri = 'sha384-' + createHash('sha384').update(appJs).digest('base64');
  const expectedCssSri = 'sha384-' + createHash('sha384').update(appCss).digest('base64');

  assert(!html.includes("'unsafe-inline'"), 'CSP must forbid unsafe-inline');
  assert(!/<style[\s>]/i.test(html), 'No inline <style> allowed');
  assert(!/<script(?![^>]*\bsrc=)/i.test(html), 'No inline <script> allowed');
  assert(!/\son[a-z]+=/i.test(html), 'No inline event handlers allowed');
  assert(
    html.includes(
      `<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; font-src 'self'; connect-src 'self' https://*.supabase.co; base-uri 'none'; form-action 'none'">`,
    ),
  );
  assert(html.includes('<meta name="referrer" content="no-referrer">'));
  assert.deepEqual(config, { configured: false });
  assert(
    html.includes(
      `<link rel="stylesheet" href="./app.css" integrity="${expectedCssSri}" crossorigin="anonymous">`,
    ),
  );
  assert(
    html.includes(
      `<script type="module" src="./app.js" integrity="${expectedJsSri}" crossorigin="anonymous"></script>`,
    ),
  );
});

test('source and built dist contain zero unisolated Web Storage, cookies, unsafe DOM sinks, third-party URLs, or secrets', () => {
  const files = [
    ...readdirSync(srcDir).map((f) => path.join(srcDir, f)),
    path.join(distDir, 'index.html'),
    path.join(distDir, 'app.js'),
    path.join(distDir, 'app.css'),
    path.join(distDir, 'config.json'),
  ];

  const alwaysForbidden = [
    /\bsessionStorage\b/,
    /\bdocument\.cookie\b/,
    /\bindexedDB\b/,
    /@supabase\/supabase-js/,
    /\.innerHTML\b/,
    /\.outerHTML\b/,
    /\.insertAdjacentHTML\b/,
    /\bdocument\.write\b/,
    /\beval\s*\(/,
    /\bnew Function\b/,
    /sb_secret_[^\s"']{6,}/,
  ];

  for (const file of files) {
    const content = readFileSync(file, 'utf8');
    for (const pat of alwaysForbidden) {
      assert(!pat.test(content), `Forbidden pattern ${pat} found in ${file}`);
    }
    if (file.startsWith(srcDir) && !file.endsWith('instance_store.ts')) {
      assert(
        !/\blocalStorage\b/.test(content),
        `localStorage must only live in instance_store.ts, found in ${file}`,
      );
    }

    // Ensure no external http:// or https:// URLs except allowed CSP / XML namespace / placeholder / official setup console links
    const urls = content.match(/https?:\/\/[^\s"'`)>;]+/g) ?? [];
    for (const u of urls) {
      const allowed =
        u === 'https://*.supabase.co' ||
        u === 'https://your-project-ref.supabase.co' ||
        u === 'https://your-project-ref.supabase.co/functions/v1/relay/' ||
        u === 'https://...' ||
        u === 'http://www.w3.org/2000/svg' ||
        u === 'https://supabase.com/dashboard' ||
        /^https:\/\/supabase\.com\/dashboard\/project\/(?:\$\{ref\}|[a-z0-9]{20}(?:\/(?:settings\/api-keys|auth\/providers|auth\/mfa))?)$/.test(
          u,
        ) ||
        u === 'https://console.firebase.google.com';
      assert(allowed, `Unexpected URL "${u}" found in ${file}`);
    }
  }
});

test('all user-visible strings live in strings.ts and cover required labels', async () => {
  const { mods, cleanup } = await loadAdminModules(['strings']);
  try {
    const { STRINGS } = mods.strings;
    assert.equal(STRINGS.devices.lastSeenNotTracked, 'Not tracked');
    assert.match(STRINGS.auth.idleTimeoutNotice, /10 minutes/i);
    assert.equal(STRINGS.invites.clearButton, 'Clear Invite');
    assert.equal(STRINGS.devices.revokeButton, 'Revoke Device');
    assert.equal(STRINGS.devices.closeAllWindowsButton, 'Close All Windows');
    assert.equal(STRINGS.routes.approveButton, 'Approve Route');
    assert.equal(STRINGS.routes.closeWindowButton, 'Close Window');
    assert.equal(STRINGS.routes.unpairButton, 'Unpair');
    assert.equal(
      STRINGS.controlPlane.permanentPairingHeadline,
      'Paired devices stay linked forever. Invites only unlock initial device setup.',
    );
    assert.equal(STRINGS.invites.presetNever, 'Never expire');
    assert.equal(STRINGS.wizard.title, '5-Minute Setup Wizard');
    assert.equal(STRINGS.wizard.runCheckButton, 'Run Integration Check');
    assert.equal(STRINGS.devices.pushBadgeReady, 'Push Ready');
    assert.equal(STRINGS.devices.pushBadgeMissing, 'No Push Token');
  } finally {
    cleanup();
  }
});
