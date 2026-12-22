#!/usr/bin/env node
/**
 * Relay SMS v2 — All-in-One Interactive Setup Wizard CLI
 *
 * Links your Supabase project, pushes database migrations, uploads ADMIN_ORIGIN
 * and optional FCM_* Edge secrets via a temporary 0600 env-file, deploys the
 * `relay` Edge function (--no-verify-jwt), creates & allowlists your single
 * admin account in `relay_private.admins (id)`, probes `/health`, and prints
 * a ready-to-open `#c=` Admin Panel setup URL plus manual Auth dashboard steps.
 *
 * Usage:
 *   node scripts/dev/setup_wizard.mjs [--ref <20-char-ref>] [--origin https://...] [--allow-unlisted] [--help]
 *
 * Security invariants:
 * - Refuses secrets (--password, --db-password, --secret-key, etc.) on CLI argv.
 * - Reads passwords interactively via hidden TTY raw mode; reads secret keys in RAM only.
 * - Writes temporary Edge secret env-files strictly with 0600 permissions inside a 0700
 *   temp directory and scrubs/deletes them unconditionally inside `finally`.
 * - Scrubs secrets (including raw and newline-escaped private keys) from error messages.
 */
import { execFileSync } from 'node:child_process';
import {
  chmodSync,
  existsSync,
  mkdtempSync,
  readdirSync,
  readFileSync,
  realpathSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import readline from 'node:readline';
import { fileURLToPath } from 'node:url';
import {
  sanitizeSecretError as baseSanitizeSecretError,
  verifyTargetRef,
} from './bootstrap_admin.mjs';

const REF_RE = /^[a-z0-9]{20}$/;
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const EMAIL_RE = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;

const UNIFIED_ANDROID_PACKAGE = 'in.relaysms.v2';
const LEGACY_SENDER_PACKAGE = 'in.relaysms.v2.sender';
const LEGACY_RECEIVER_PACKAGE = 'in.relaysms.v2.receiver';

const FORBIDDEN_SECRET_FLAGS = new Set([
  '--db-password',
  '--admin-password',
  '--secret',
  '--secret-key',
  '--service-role',
  '--service-role-key',
  '--private-key',
  '--fcm-private-key',
  '--supabase-secret',
  '--token',
]);

export { verifyTargetRef };

export function isMainModule(metaUrl, entryArg = process.argv[1]) {
  if (!entryArg) return false;
  const selfPath = fileURLToPath(metaUrl);
  try {
    return realpathSync(entryArg) === realpathSync(selfPath);
  } catch {
    return path.resolve(entryArg) === path.resolve(selfPath);
  }
}

export function containsForbiddenSecretPattern(value) {
  if (typeof value !== 'string') return false;
  const lower = value.toLowerCase();
  return (
    lower.includes('sb_secret_') ||
    lower.includes('-----begin private key-----') ||
    lower.includes('-----begin rsa private key-----')
  );
}

export function validateHttpsOrigin(raw) {
  if (typeof raw !== 'string') return null;
  const trimmed = raw.trim();
  if (!trimmed) return null;
  try {
    const u = new URL(trimmed);
    if (u.protocol !== 'https:' || !u.hostname) return null;
    if (u.search || u.hash || u.username || u.password) return null;
    if (u.pathname && u.pathname !== '/') return null;
    return u.origin;
  } catch {
    return null;
  }
}

export function parseSetupArgs(argv) {
  const out = { ref: null, origin: null, allowUnlisted: false, help: false };
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--help' || arg === '-h') {
      out.help = true;
      continue;
    }
    if (arg === '--allow-unlisted') {
      out.allowUnlisted = true;
      continue;
    }
    if (arg === '--password' || arg?.startsWith('--password=')) {
      throw new Error('Refusing --password on CLI arguments; password must be entered interactively on TTY.');
    }
    const eqIdx = typeof arg === 'string' ? arg.indexOf('=') : -1;
    const flagName = eqIdx > 0 ? arg.slice(0, eqIdx) : arg;
    if (FORBIDDEN_SECRET_FLAGS.has(flagName)) {
      throw new Error(
        `Refusing ${flagName} on CLI arguments; secrets must be entered interactively on TTY or loaded from a local file.`,
      );
    }
    if (flagName === '--ref') {
      const val = eqIdx > 0 ? arg.slice(eqIdx + 1) : argv[++i];
      if (!val || val.startsWith('--')) {
        throw new Error('Missing value for --ref.');
      }
      if (!REF_RE.test(val)) {
        throw new Error('Invalid --ref; expected 20 lowercase alphanumeric characters.');
      }
      out.ref = val;
      continue;
    }
    if (flagName === '--origin') {
      const val = eqIdx > 0 ? arg.slice(eqIdx + 1) : argv[++i];
      if (!val || val.startsWith('--')) {
        throw new Error('Missing value for --origin.');
      }
      const cleanOrigin = validateHttpsOrigin(val);
      if (!cleanOrigin) {
        throw new Error('--origin must be an exact HTTPS origin (e.g. https://user.github.io) without path, query, or hash.');
      }
      out.origin = cleanOrigin;
      continue;
    }
    throw new Error(`Unknown argument: ${arg}`);
  }
  return out;
}

export function selectResolvedCliBinary(candidates, platform = process.platform) {
  if (!Array.isArray(candidates)) return null;
  const cleaned = candidates
    .map((line) => (typeof line === 'string' ? line.trim() : ''))
    .filter(Boolean);
  if (platform === 'win32') {
    return cleaned.find((entry) => entry.toLowerCase().endsWith('.exe')) ?? null;
  }
  return cleaned[0] ?? null;
}

export function resolveSupabaseCli(
  env = process.env,
  {
    platform = process.platform,
    arch = process.arch,
    execFileSyncImpl = execFileSync,
  } = {},
) {
  if (env.SUPABASE_CLI) return env.SUPABASE_CLI;
  const whichCmd = platform === 'win32' ? 'where' : 'which';
  try {
    const out = execFileSyncImpl(whichCmd, ['supabase'], {
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'ignore'],
    });
    const found = selectResolvedCliBinary(String(out).split(/\r?\n/), platform);
    if (found) return found;
  } catch {
    // Fall through to npx cache scan / direct PATH check.
  }

  const npxRoots = [path.join(os.homedir(), '.npm', '_npx')];
  if (platform === 'win32' && env.LOCALAPPDATA) {
    npxRoots.push(path.join(env.LOCALAPPDATA, 'npm-cache', '_npx'));
  }
  const exeSuffix = platform === 'win32' ? '.exe' : '';
  const platformPkgs =
    platform === 'win32'
      ? [`cli-${platform}-${arch}`, 'cli-win32-x64', 'cli-win32-arm64']
      : [`cli-${platform}-${arch}`, 'cli-linux-x64', 'cli-darwin-arm64', 'cli-darwin-x64'];

  for (const npxRoot of npxRoots) {
    if (!existsSync(npxRoot)) continue;
    for (const entry of readdirSync(npxRoot)) {
      for (const pkg of platformPkgs) {
        const nativeBin = path.join(npxRoot, entry, 'node_modules', '@supabase', pkg, 'bin', `supabase${exeSuffix}`);
        if (existsSync(nativeBin)) return nativeBin;
      }
      const dotBin = path.join(npxRoot, entry, 'node_modules', '.bin', `supabase${exeSuffix}`);
      if (existsSync(dotBin)) return dotBin;
    }
  }

  const directCmd = platform === 'win32' ? 'supabase.exe' : 'supabase';
  try {
    execFileSyncImpl(directCmd, ['--version'], { stdio: ['ignore', 'ignore', 'ignore'] });
    return directCmd;
  } catch {
    // Not executable directly either.
  }

  throw new Error('Supabase CLI not found on PATH or npx cache. Install supabase or set SUPABASE_CLI.');
}

export function sanitizeSecretError(err, secrets = []) {
  const expanded = [];
  for (const s of secrets) {
    if (typeof s === 'string' && s.length >= 6) {
      expanded.push(s);
      const escaped = s.replace(/\r?\n/g, '\\n');
      if (escaped !== s) expanded.push(escaped);
      const unescaped = s.replace(/\\n/g, '\n');
      if (unescaped !== s) expanded.push(unescaped);
    }
  }
  let msg = baseSanitizeSecretError(err, expanded);
  msg = msg.replace(
    /-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----/g,
    '[REDACTED]',
  );
  msg = msg.replace(/sb_secret_[^\s"']+/g, '[REDACTED]');
  msg = msg.replace(/sbp_[^\s"']+/g, '[REDACTED]');
  return msg;
}

export function extractGoogleServicesConfig(rawText) {
  let parsed;
  try {
    parsed = JSON.parse(rawText);
  } catch {
    throw new Error('Invalid google-services.json: failed to parse JSON.');
  }
  if (!parsed || typeof parsed !== 'object' || !parsed.project_info || !Array.isArray(parsed.client)) {
    throw new Error('Invalid google-services.json structure.');
  }

  const projectId = typeof parsed.project_info.project_id === 'string' ? parsed.project_info.project_id.trim() : '';
  const senderId =
    typeof parsed.project_info.project_number === 'string' ? parsed.project_info.project_number.trim() : '';

  let apiKey = '';
  let unifiedAppId = '';
  let senderAppId = '';
  let receiverAppId = '';
  let firstAndroidAppId = '';
  let firstAndroidApiKey = '';

  for (const client of parsed.client) {
    const pkg =
      typeof client?.client_info?.android_client_info?.package_name === 'string'
        ? client.client_info.android_client_info.package_name.trim()
        : '';
    const appId =
      typeof client?.client_info?.mobilesdk_app_id === 'string' ? client.client_info.mobilesdk_app_id.trim() : '';
    const key = typeof client?.api_key?.[0]?.current_key === 'string' ? client.api_key[0].current_key.trim() : '';

    if (containsForbiddenSecretPattern(key) || containsForbiddenSecretPattern(appId)) {
      throw new Error('Refusing secret material in google-services.json fields.');
    }

    if (key && !apiKey) apiKey = key;
    if (!firstAndroidAppId && appId && (pkg || appId.includes(':android:'))) {
      firstAndroidAppId = appId;
      firstAndroidApiKey = key;
    }

    if (pkg === UNIFIED_ANDROID_PACKAGE && appId) {
      unifiedAppId = appId;
      if (key) apiKey = key;
    } else if (pkg === LEGACY_SENDER_PACKAGE && appId) {
      senderAppId = appId;
      if (key) apiKey = key;
    } else if (pkg === LEGACY_RECEIVER_PACKAGE && appId) {
      receiverAppId = appId;
      if (key) apiKey = key;
    }
  }

  if (!unifiedAppId && !senderAppId && !receiverAppId && firstAndroidAppId) {
    unifiedAppId = firstAndroidAppId;
    if (firstAndroidApiKey && !apiKey) apiKey = firstAndroidApiKey;
  }

  if (
    containsForbiddenSecretPattern(projectId) ||
    containsForbiddenSecretPattern(senderId) ||
    containsForbiddenSecretPattern(apiKey)
  ) {
    throw new Error('Refusing secret material in google-services.json fields.');
  }

  if (!projectId || !senderId || !apiKey || (!unifiedAppId && !senderAppId && !receiverAppId)) {
    throw new Error('google-services.json is missing project_id, project_number, api_key, or Android app_id.');
  }

  const out = { projectId, senderId, apiKey };
  if (unifiedAppId) out.appId = unifiedAppId;
  if (senderAppId) out.senderAppId = senderAppId;
  if (receiverAppId) out.receiverAppId = receiverAppId;
  return out;
}

export function parseFcmServiceAccountJson(rawText) {
  let parsed;
  try {
    parsed = JSON.parse(rawText);
  } catch {
    throw new Error('Invalid FCM service-account JSON file.');
  }
  if (!parsed || typeof parsed !== 'object') {
    throw new Error('Invalid FCM service-account JSON structure.');
  }

  const projectId = typeof parsed.project_id === 'string' ? parsed.project_id.trim() : '';
  const clientEmail = typeof parsed.client_email === 'string' ? parsed.client_email.trim() : '';
  const privateKey = typeof parsed.private_key === 'string' ? parsed.private_key : '';

  if (!projectId || /[\r\n"=]/.test(projectId)) {
    throw new Error('FCM service-account JSON missing valid project_id.');
  }
  if (!clientEmail || !EMAIL_RE.test(clientEmail) || /[\r\n"=]/.test(clientEmail)) {
    throw new Error('FCM service-account JSON missing valid client_email.');
  }
  if (
    !privateKey ||
    !/-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----/.test(privateKey) ||
    !/-----END [A-Z0-9 ]*PRIVATE KEY-----/.test(privateKey) ||
    privateKey.includes('"')
  ) {
    throw new Error('FCM service-account JSON missing valid PEM private_key.');
  }

  return { projectId, clientEmail, privateKey };
}

export function buildSecretsEnvFilePayload({ adminOrigin, fcm = null }) {
  const cleanOrigin = validateHttpsOrigin(adminOrigin);
  if (!cleanOrigin) {
    throw new Error('Invalid adminOrigin for secrets env-file (expected HTTPS origin).');
  }
  const lines = [`ADMIN_ORIGIN=${cleanOrigin}`];
  if (fcm) {
    if (!fcm.projectId || /[\r\n"=]/.test(fcm.projectId)) {
      throw new Error('Invalid FCM projectId for secrets env-file.');
    }
    if (!fcm.clientEmail || /[\r\n"=]/.test(fcm.clientEmail)) {
      throw new Error('Invalid FCM clientEmail for secrets env-file.');
    }
    if (!fcm.privateKey || fcm.privateKey.includes('"')) {
      throw new Error('Invalid FCM privateKey for secrets env-file.');
    }
    const escapedPk = fcm.privateKey.replace(/\r\n/g, '\n').replace(/\n/g, '\\n');
    lines.push(`FCM_PROJECT_ID=${fcm.projectId}`);
    lines.push(`FCM_CLIENT_EMAIL=${fcm.clientEmail}`);
    lines.push(`FCM_PRIVATE_KEY="${escapedPk}"`);
  }
  return `${lines.join('\n')}\n`;
}

export async function withTempSecretEnvFile(payload, callback) {
  const tmpDir = mkdtempSync(path.join(os.tmpdir(), 'relaysms-setup-'), { mode: 0o700 });
  try {
    chmodSync(tmpDir, 0o700);
  } catch {
    // Best-effort POSIX permissions; Windows does not use POSIX mode bits.
  }
  const envFile = path.join(tmpDir, 'secrets.env');
  try {
    writeFileSync(envFile, payload, { encoding: 'utf8', mode: 0o600 });
    try {
      chmodSync(envFile, 0o600);
    } catch {
      // Best-effort POSIX permissions.
    }
    return await callback(envFile);
  } finally {
    try {
      if (existsSync(envFile)) {
        writeFileSync(envFile, '\0'.repeat(Math.max(16, payload.length)), { encoding: 'utf8', mode: 0o600 });
      }
    } catch {
      // Ignore overwrite errors before directory removal.
    }
    rmSync(tmpDir, { recursive: true, force: true });
  }
}

export function buildAdminConfigHashUrl({
  origin,
  supabaseUrl,
  publishableKey,
  relayUrl = null,
  firebase = null,
  adminPath = null,
}) {
  const cleanOrigin = validateHttpsOrigin(origin);
  if (!cleanOrigin) {
    throw new Error('Invalid Admin origin for setup URL.');
  }
  const cleanSupabaseUrl = validateHttpsOrigin(supabaseUrl);
  if (!cleanSupabaseUrl) {
    throw new Error('Invalid Supabase URL for setup URL.');
  }
  const cleanKey = typeof publishableKey === 'string' ? publishableKey.trim() : '';
  if (!cleanKey || containsForbiddenSecretPattern(cleanKey)) {
    throw new Error('Invalid or secret publishableKey refused in setup URL.');
  }

  let cleanRelayUrl = `${cleanSupabaseUrl}/functions/v1/relay/`;
  if (typeof relayUrl === 'string' && relayUrl.trim()) {
    const parsedRelay = new URL(relayUrl.trim());
    if (
      parsedRelay.protocol !== 'https:' ||
      !parsedRelay.hostname ||
      parsedRelay.search ||
      parsedRelay.hash ||
      parsedRelay.username ||
      parsedRelay.password
    ) {
      throw new Error('Invalid relayUrl for setup URL.');
    }
    cleanRelayUrl = parsedRelay.pathname.endsWith('/')
      ? `${parsedRelay.origin}${parsedRelay.pathname}`
      : `${parsedRelay.origin}${parsedRelay.pathname}/`;
  }

  let cleanFirebase;
  if (firebase && typeof firebase === 'object') {
    const fb = {
      projectId: String(firebase.projectId ?? '').trim(),
      senderId: String(firebase.senderId ?? '').trim(),
      apiKey: String(firebase.apiKey ?? '').trim(),
      ...(firebase.appId ? { appId: String(firebase.appId).trim() } : {}),
      ...(firebase.senderAppId ? { senderAppId: String(firebase.senderAppId).trim() } : {}),
      ...(firebase.receiverAppId ? { receiverAppId: String(firebase.receiverAppId).trim() } : {}),
    };
    if (Object.values(fb).some((v) => containsForbiddenSecretPattern(v))) {
      throw new Error('Refusing secret field inside Firebase public config.');
    }
    if (fb.projectId || fb.senderId || fb.apiKey || fb.appId || fb.senderAppId || fb.receiverAppId) {
      cleanFirebase = fb;
    }
  }

  const host = new URL(cleanOrigin).hostname.toLowerCase();
  let resolvedPath;
  if (typeof adminPath === 'string' && adminPath.trim()) {
    const p = adminPath.trim();
    const withLeading = p.startsWith('/') ? p : `/${p}`;
    resolvedPath = withLeading.endsWith('/') ? withLeading : `${withLeading}/`;
  } else {
    resolvedPath = host === '127.0.0.1' || host === 'localhost' ? '/' : '/relay-sms/admin/';
  }

  const payload = {
    supabaseUrl: cleanSupabaseUrl,
    publishableKey: cleanKey,
    relayUrl: cleanRelayUrl,
    ...(cleanFirebase ? { firebase: cleanFirebase } : {}),
  };
  const encoded = Buffer.from(JSON.stringify(payload), 'utf8').toString('base64url');
  return `${cleanOrigin}${resolvedPath}#c=${encoded}`;
}

function expandUserPath(rawPath) {
  let cleaned = rawPath.trim();
  if (
    (cleaned.startsWith('"') && cleaned.endsWith('"')) ||
    (cleaned.startsWith("'") && cleaned.endsWith("'"))
  ) {
    cleaned = cleaned.slice(1, -1).trim();
  }
  if (cleaned === '~') return os.homedir();
  if (cleaned.startsWith('~/') || cleaned.startsWith('~\\')) {
    return path.resolve(path.join(os.homedir(), cleaned.slice(2)));
  }
  return path.resolve(cleaned);
}

function promptLine(question) {
  return new Promise((resolve, reject) => {
    const rl = readline.createInterface({
      input: process.stdin,
      output: process.stderr,
      terminal: true,
    });
    rl.question(question, (answer) => {
      rl.close();
      resolve(answer.trim());
    });
    rl.on('SIGINT', () => {
      rl.close();
      reject(new Error('Aborted by user.'));
    });
  });
}

function promptHidden(question) {
  return new Promise((resolve, reject) => {
    if (!process.stdin.isTTY || typeof process.stdin.setRawMode !== 'function') {
      reject(new Error('Interactive TTY is required for hidden password entry.'));
      return;
    }
    process.stderr.write(question);
    const chars = [];
    const stdin = process.stdin;
    const wasRaw = Boolean(stdin.isRaw);
    stdin.setRawMode(true);
    stdin.resume();
    stdin.setEncoding('utf8');

    const cleanup = () => {
      stdin.removeListener('data', onData);
      stdin.setRawMode(wasRaw);
      stdin.pause();
    };

    const onData = (chunk) => {
      for (const ch of chunk) {
        if (ch === '\r' || ch === '\n') {
          cleanup();
          process.stderr.write('\n');
          resolve(chars.join(''));
          chars.length = 0;
          return;
        }
        if (ch === '\u0003' || ch === '\u0004') {
          cleanup();
          chars.length = 0;
          process.stderr.write('\n');
          reject(new Error('Aborted by user.'));
          return;
        }
        if (ch === '\u007f' || ch === '\b') {
          if (chars.length > 0) chars.pop();
          continue;
        }
        if (ch.charCodeAt(0) >= 0x20) {
          chars.push(ch);
        }
      }
    };

    stdin.on('data', onData);
  });
}

function runSupabase(cli, cliArgs, { cwd, env = process.env, sensitive = [] } = {}) {
  try {
    return execFileSync(cli, cliArgs, {
      cwd,
      env,
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'pipe'],
      maxBuffer: 4 * 1024 * 1024,
    });
  } catch (err) {
    const stderr = err && typeof err === 'object' && 'stderr' in err ? String(err.stderr || '') : '';
    const detail = stderr.trim() || (err instanceof Error ? err.message : String(err));
    throw new Error(sanitizeSecretError(`supabase ${cliArgs.slice(0, 2).join(' ')} failed: ${detail}`, sensitive));
  }
}

function fetchApiKeysInRam(cli, ref, repoRoot, sensitive) {
  const out = runSupabase(
    cli,
    ['projects', 'api-keys', `--remote=${ref}`, '--reveal', '-o', 'json'],
    { cwd: repoRoot, sensitive },
  );
  const keys = JSON.parse(out);
  const publishableKey = keys.find((k) => k.type === 'publishable')?.api_key || null;
  const secretKey = keys.find((k) => k.type === 'secret')?.api_key || null;
  if (!publishableKey || !secretKey) {
    throw new Error('Project must have active publishable (sb_publishable_...) and secret (sb_secret_...) API keys.');
  }
  sensitive.push(secretKey);
  return { publishableKey, secretKey };
}

async function createOrResolveAdminUser({ baseUrl, secretKey, email, password, sensitive }) {
  const createRes = await fetch(`${baseUrl}/auth/v1/admin/users`, {
    method: 'POST',
    redirect: 'error',
    headers: {
      apikey: secretKey,
      'Content-Type': 'application/json',
    },
    body: JSON.stringify({
      email,
      password,
      email_confirm: true,
    }),
  });
  const bodyText = await createRes.text();
  let created = null;
  try {
    created = bodyText ? JSON.parse(bodyText) : null;
  } catch {
    created = null;
  }

  if (createRes.ok) {
    const uid = typeof created?.id === 'string' ? created.id : '';
    if (!UUID_RE.test(uid)) {
      throw new Error('GoTrue admin user response missing valid UUID.');
    }
    return { uid, createdNew: true };
  }

  const errCode = typeof created?.error_code === 'string' ? created.error_code : '';
  const errMsg = typeof created?.msg === 'string' ? created.msg : typeof created?.message === 'string' ? created.message : '';
  if (createRes.status === 422 || errCode === 'email_exists' || /already/i.test(errMsg)) {
    const listRes = await fetch(`${baseUrl}/auth/v1/admin/users?page=1&per_page=1000`, {
      method: 'GET',
      redirect: 'error',
      headers: { apikey: secretKey },
    });
    if (listRes.ok) {
      const listJson = await listRes.json().catch(() => null);
      const users = Array.isArray(listJson?.users) ? listJson.users : [];
      const match = users.find((u) => typeof u?.email === 'string' && u.email.toLowerCase() === email.toLowerCase());
      if (match && UUID_RE.test(String(match.id))) {
        const reuse = await promptLine(`Admin user "${email}" already exists (${match.id}). Allowlist this UUID? [Y/n]: `);
        if (reuse === '' || /^y(es)?$/i.test(reuse)) {
          return { uid: String(match.id), createdNew: false };
        }
        throw new Error('Aborted: existing admin user was not allowlisted.');
      }
    }
  }

  throw new Error(sanitizeSecretError(`GoTrue admin user creation failed (HTTP ${createRes.status}).`, sensitive));
}

function printUsage() {
  console.log(
    [
      'Usage: node scripts/dev/setup_wizard.mjs [--ref <20-char-ref>] [--origin https://...] [--allow-unlisted] [--help]',
      '',
      'All-in-one interactive setup helper for self-hosting Relay SMS v2:',
      '  1. Checks Node 20+ and Supabase CLI authentication',
      '  2. Links project and pushes backend/supabase/migrations',
      '  3. Reads google-services.json (public) and optional FCM service-account JSON',
      '  4. Sets ADMIN_ORIGIN and FCM_* secrets via temporary 0600 env-file',
      '  5. Deploys `relay` Edge function (--no-verify-jwt --use-api)',
      '  6. Creates & allowlists admin user in relay_private.admins (id)',
      '  7. Probes live /functions/v1/relay/health and prints #c= Admin Panel setup URL',
    ].join('\n'),
  );
}

async function main() {
  const args = parseSetupArgs(process.argv.slice(2));
  if (args.help) {
    printUsage();
    return;
  }

  if (!process.stdin.isTTY || !process.stderr.isTTY) {
    throw new Error('setup_wizard.mjs must be run interactively on a TTY.');
  }

  const nodeMajor = Number(process.versions.node.split('.')[0]);
  if (!Number.isInteger(nodeMajor) || nodeMajor < 20) {
    throw new Error(`Node.js 20+ is required (detected ${process.versions.node}).`);
  }

  const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
  const cli = resolveSupabaseCli();
  const sensitive = [];
  for (const envKey of ['SUPABASE_ACCESS_TOKEN', 'SUPABASE_DB_PASSWORD', 'SUPABASE_SECRET_KEY']) {
    if (process.env[envKey]) sensitive.push(process.env[envKey]);
  }

  try {
    process.stderr.write('=== Relay SMS v2 All-in-One Setup Wizard ===\n');
    process.stderr.write('1/7 Checking Supabase CLI login...\n');
    try {
      runSupabase(cli, ['projects', 'list', '-o', 'json'], { cwd: repoRoot, sensitive });
    } catch (authErr) {
      throw new Error(
        `${sanitizeSecretError(authErr, sensitive)}\nRun "supabase login" (or export SUPABASE_ACCESS_TOKEN) and re-run.`,
      );
    }

    let ref = args.ref;
    if (!ref) {
      ref = await promptLine('Supabase Project Ref (20 lowercase chars from dashboard URL): ');
    }
    await verifyTargetRef(ref, args.allowUnlisted);

    let adminOrigin = args.origin;
    while (!adminOrigin) {
      const originInput = await promptLine(
        'Admin Panel HTTPS Origin (e.g. https://<username>.github.io or https://127.0.0.1:4173): ',
      );
      adminOrigin = validateHttpsOrigin(originInput);
      if (!adminOrigin) {
        process.stderr.write('Invalid origin. Enter an exact https:// origin with no path, query, or hash.\n');
      }
    }

    process.stderr.write('\n2/7 Linking Supabase project and pushing database migrations...\n');
    let dbPassword = process.env.SUPABASE_DB_PASSWORD || '';
    if (!dbPassword) {
      dbPassword = await promptHidden(
        'Supabase Database Password (hidden; leave empty if SUPABASE_DB_PASSWORD is already configured or project linked): ',
      );
    }
    if (dbPassword) sensitive.push(dbPassword);

    const linkEnv = dbPassword ? { ...process.env, SUPABASE_DB_PASSWORD: dbPassword } : { ...process.env };
    runSupabase(cli, ['link', '--workdir', 'backend', '--project-ref', ref, '--yes'], {
      cwd: repoRoot,
      env: linkEnv,
      sensitive,
    });
    runSupabase(cli, ['db', 'push', '--workdir', 'backend', '--linked', '--yes'], {
      cwd: repoRoot,
      env: linkEnv,
      sensitive,
    });
    dbPassword = '';

    process.stderr.write('\n3/7 Reading Firebase configuration (local files only)...\n');
    let firebaseConfig = null;
    while (true) {
      const gsPathRaw = await promptLine(
        'Path to google-services.json for in.relaysms.v2 (press Enter to skip and drop in browser later): ',
      );
      if (!gsPathRaw) break;
      try {
        const gsText = readFileSync(expandUserPath(gsPathRaw), 'utf8');
        firebaseConfig = extractGoogleServicesConfig(gsText);
        process.stderr.write(
          `Loaded Firebase public config (projectId=${firebaseConfig.projectId}, appId=${firebaseConfig.appId || 'legacy'}).\n`,
        );
        break;
      } catch (err) {
        process.stderr.write(`Error reading google-services.json: ${sanitizeSecretError(err, sensitive)}\n`);
      }
    }

    let fcmServiceAccount = null;
    while (true) {
      const saPathRaw = await promptLine(
        'Path to Firebase Service Account JSON for FCM push wakes (press Enter to skip for polling-only): ',
      );
      if (!saPathRaw) break;
      let saText = '';
      try {
        saText = readFileSync(expandUserPath(saPathRaw), 'utf8');
        sensitive.push(saText);
        fcmServiceAccount = parseFcmServiceAccountJson(saText);
        sensitive.push(fcmServiceAccount.privateKey);
        process.stderr.write(`Loaded FCM service account (projectId=${fcmServiceAccount.projectId}).\n`);
        break;
      } catch (err) {
        process.stderr.write(
          `Error reading FCM service-account JSON: ${sanitizeSecretError(err, sensitive)}\n`,
        );
      } finally {
        saText = '';
      }
    }

    process.stderr.write('\n4/7 Setting Edge secrets (ADMIN_ORIGIN' + (fcmServiceAccount ? ' + FCM_*' : '') + ') via 0600 temp env-file...\n');
    const envPayload = buildSecretsEnvFilePayload({ adminOrigin, fcm: fcmServiceAccount });
    sensitive.push(envPayload);
    await withTempSecretEnvFile(envPayload, async (envFilePath) => {
      runSupabase(
        cli,
        ['secrets', 'set', '--env-file', envFilePath, '--workdir', 'backend', `--remote=${ref}`, '--yes'],
        { cwd: repoRoot, sensitive },
      );
    });
    if (fcmServiceAccount) fcmServiceAccount.privateKey = '';

    process.stderr.write('\n5/7 Deploying `relay` Edge function (--no-verify-jwt --use-api)...\n');
    runSupabase(
      cli,
      ['functions', 'deploy', 'relay', '--workdir', 'backend', `--remote=${ref}`, '--no-verify-jwt', '--use-api', '--yes'],
      { cwd: repoRoot, sensitive },
    );

    process.stderr.write('\n6/7 Creating and allowlisting admin user...\n');
    const { publishableKey, secretKey } = fetchApiKeysInRam(cli, ref, repoRoot, sensitive);
    let email = '';
    while (!EMAIL_RE.test(email)) {
      email = await promptLine('Admin email: ');
      if (!EMAIL_RE.test(email)) {
        process.stderr.write('Enter a valid email address.\n');
      }
    }

    let password = await promptHidden('Admin password (hidden, min 12 chars): ');
    let confirm = await promptHidden('Confirm admin password (hidden): ');
    if (password.length < 12) {
      throw new Error('Password must be at least 12 characters.');
    }
    if (password !== confirm) {
      throw new Error('Passwords do not match.');
    }
    sensitive.push(password, confirm);
    confirm = '';

    const baseUrl = `https://${ref}.supabase.co`;
    const { uid, createdNew } = await createOrResolveAdminUser({
      baseUrl,
      secretKey,
      email,
      password,
      sensitive,
    });
    password = '';

    try {
      runSupabase(
        cli,
        [
          'db',
          'query',
          `--remote=${ref}`,
          '--yes',
          '-o',
          'json',
          `insert into relay_private.admins (id) values ('${uid}') on conflict (id) do nothing;`,
        ],
        { cwd: repoRoot, sensitive },
      );
    } catch (dbErr) {
      if (createdNew) {
        await fetch(`${baseUrl}/auth/v1/admin/users/${uid}`, {
          method: 'DELETE',
          redirect: 'error',
          headers: { apikey: secretKey },
        }).catch(() => {});
      }
      throw dbErr;
    }

    process.stderr.write('\n7/7 Probing live /functions/v1/relay/health...\n');
    const healthUrl = `${baseUrl}/functions/v1/relay/health`;
    const healthRes = await fetch(healthUrl, {
      method: 'GET',
      redirect: 'error',
      headers: { Origin: adminOrigin },
    });
    const healthJson = await healthRes.json().catch(() => null);
    const corsOrigin = healthRes.headers.get('access-control-allow-origin');
    if (healthRes.status !== 200 || !healthJson || healthJson.ok !== true || corsOrigin !== adminOrigin) {
      throw new Error(
        `Live /health check mismatch (status=${healthRes.status}, ok=${Boolean(healthJson?.ok)}, cors=${corsOrigin || 'missing'}).`,
      );
    }

    const setupUrl = buildAdminConfigHashUrl({
      origin: adminOrigin,
      supabaseUrl: baseUrl,
      publishableKey,
      relayUrl: `${baseUrl}/functions/v1/relay/`,
      firebase: firebaseConfig,
    });

    console.log('\n=== Setup Complete ===');
    console.log(`Admin allowlisted: sub=${uid}`);
    console.log(`Live Edge /health: OK (CORS origin=${corsOrigin})`);
    console.log('\nRequired manual Supabase Dashboard security toggles:');
    console.log(`  1. Disable Email Signups: https://supabase.com/dashboard/project/${ref}/auth/providers`);
    console.log(`     -> Email provider -> Enable Sign Ups = OFF`);
    console.log(`  2. Enable TOTP MFA:       https://supabase.com/dashboard/project/${ref}/auth/mfa`);
    console.log(`     -> Enable TOTP (App Authenticator) = ON`);
    console.log(`  3. Verify API Keys:       https://supabase.com/dashboard/project/${ref}/settings/api-keys`);
    console.log(`     -> Disable legacy anon & service_role JWT keys if present`);
    console.log('\nOpen this public-only Admin Panel URL to sign in, enroll TOTP, and run the Integration Check:');
    console.log(`  ${setupUrl}`);
    console.log('\nNote: #c= contains public instance parameters only (zero secrets) and clears automatically on load.');
  } catch (err) {
    throw new Error(sanitizeSecretError(err, sensitive));
  }
}

if (isMainModule(import.meta.url)) {
  main().catch((err) => {
    console.error(`Error: ${err instanceof Error ? err.message : String(err)}`);
    process.exit(1);
  });
}
