#!/usr/bin/env node
/**
 * Relay SMS v2 — Local Admin Bootstrap CLI
 *
 * Provisions the single admin account in Supabase Auth (email_confirm: true)
 * and inserts its UUID into relay_private.admins.
 *
 * Usage:
 *   node scripts/dev/bootstrap_admin.mjs --ref <staging-project-ref> [--allow-unlisted]
 *
 * Security invariants:
 * - Prompts interactively on TTY for email and hidden (non-echoed) password.
 * - Fetches sb_secret_... into RAM only via `supabase projects api-keys --reveal`.
 * - Never writes secrets, passwords, or JWTs to disk or logs.
 */
import { execFileSync } from 'node:child_process';
import { existsSync, readdirSync } from 'node:fs';
import { readFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import readline from 'node:readline';
import { fileURLToPath } from 'node:url';

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const REF_RE = /^[a-z0-9]{20}$/;
const EMAIL_RE = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;

export function parseBootstrapArgs(argv) {
  const out = { ref: null, allowUnlisted: false, help: false };
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--help' || arg === '-h') {
      out.help = true;
    } else if (arg === '--ref') {
      out.ref = argv[++i] ?? null;
    } else if (arg === '--allow-unlisted') {
      out.allowUnlisted = true;
    } else if (arg === '--password' || arg?.startsWith('--password=')) {
      throw new Error('Refusing --password on CLI arguments; password must be entered interactively on TTY.');
    } else {
      throw new Error(`Unknown argument: ${arg}`);
    }
  }
  return out;
}

export function resolveSupabaseCli(env = process.env) {
  if (env.SUPABASE_CLI) return env.SUPABASE_CLI;
  try {
    const found = execFileSync('which', ['supabase'], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] }).trim();
    if (found) return found;
  } catch {
    // Not on PATH; inspect npx cache below.
  }
  const npxRoot = path.join(os.homedir(), '.npm', '_npx');
  if (existsSync(npxRoot)) {
    for (const entry of readdirSync(npxRoot)) {
      const nativeBin = path.join(npxRoot, entry, 'node_modules', '@supabase', 'cli-linux-x64', 'bin', 'supabase');
      if (existsSync(nativeBin)) return nativeBin;
      const dotBin = path.join(npxRoot, entry, 'node_modules', '.bin', 'supabase');
      if (existsSync(dotBin)) return dotBin;
    }
  }
  throw new Error('Supabase CLI not found on PATH or npx cache. Install supabase or set SUPABASE_CLI.');
}

export function sanitizeSecretError(err, secrets = []) {
  let msg = err instanceof Error ? err.message : String(err);
  for (const s of secrets) {
    if (typeof s === 'string' && s.length >= 6) {
      msg = msg.split(s).join('[REDACTED]');
    }
  }
  return msg;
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

export async function verifyTargetRef(
  ref,
  allowUnlisted,
  {
    allowlistUrl = new URL('../ops/staging-allowlist.json', import.meta.url),
    isTTY = process.stdin.isTTY,
    prompt = promptLine,
  } = {},
) {
  if (!ref || !REF_RE.test(ref)) {
    throw new Error('Pass --ref <20-char-supabase-project-ref>.');
  }
  let refs = [];
  try {
    const allowlist = JSON.parse(await readFile(allowlistUrl, 'utf8'));
    refs = Array.isArray(allowlist.allowedStagingRefs) ? allowlist.allowedStagingRefs : [];
  } catch (err) {
    if (!(err && typeof err === 'object' && 'code' in err && err.code === 'ENOENT')) {
      throw err;
    }
  }
  if (refs.includes(ref)) {
    process.stderr.write(`Target ref: ${ref} (verified against scripts/ops/staging-allowlist.json)\n`);
    return;
  }
  if (allowUnlisted) {
    process.stderr.write(`Target ref: ${ref} (explicit --allow-unlisted)\n`);
    return;
  }
  if (!isTTY) {
    throw new Error(`Ref "${ref}" is not in scripts/ops/staging-allowlist.json; confirm interactively or pass --allow-unlisted.`);
  }
  const typed = await prompt(`Ref "${ref}" is not in scripts/ops/staging-allowlist.json. Re-type ref to confirm: `);
  if (typed !== ref) {
    throw new Error('Target ref confirmation did not match.');
  }
}

function fetchSecretKeyInRam(cli, ref) {
  const out = execFileSync(
    cli,
    ['projects', 'api-keys', `--remote=${ref}`, '--reveal', '-o', 'json'],
    { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 2 * 1024 * 1024 },
  );
  const keys = JSON.parse(out);
  const secretKey = keys.find((k) => k.type === 'secret')?.api_key || null;
  if (!secretKey) {
    throw new Error('No secret API key (sb_secret_...) returned for target project.');
  }
  return secretKey;
}

function runRemoteSql(cli, ref, sql) {
  const out = execFileSync(
    cli,
    ['db', 'query', `--remote=${ref}`, '--yes', '-o', 'json', sql],
    { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 2 * 1024 * 1024 },
  );
  return JSON.parse(out);
}

async function main() {
  const args = parseBootstrapArgs(process.argv.slice(2));
  if (args.help) {
    console.log('Usage: node scripts/dev/bootstrap_admin.mjs --ref <20-char-project-ref> [--allow-unlisted]');
    return;
  }

  if (!process.stdin.isTTY || !process.stderr.isTTY) {
    throw new Error('bootstrap_admin.mjs must be run interactively on a TTY.');
  }

  await verifyTargetRef(args.ref, args.allowUnlisted);
  const cli = resolveSupabaseCli();

  const email = await promptLine('Admin email: ');
  if (!EMAIL_RE.test(email)) {
    throw new Error('Enter a valid email address.');
  }

  let password = await promptHidden('Admin password (hidden, min 12 chars): ');
  let confirm = await promptHidden('Confirm admin password (hidden): ');
  const sensitive = [];

  try {
    if (password.length < 12) {
      throw new Error('Password must be at least 12 characters.');
    }
    if (password !== confirm) {
      throw new Error('Passwords do not match.');
    }
    sensitive.push(password, confirm);
    confirm = '';

    const secretKey = fetchSecretKeyInRam(cli, args.ref);
    sensitive.push(secretKey);

    const baseUrl = `https://${args.ref}.supabase.co`;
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
    password = '';

    const bodyText = await createRes.text();
    let created = null;
    try {
      created = bodyText ? JSON.parse(bodyText) : null;
    } catch {
      created = null;
    }
    if (!createRes.ok) {
      throw new Error(`GoTrue admin user creation failed (HTTP ${createRes.status}).`);
    }

    const uid = typeof created?.id === 'string' ? created.id : '';
    if (!UUID_RE.test(uid)) {
      throw new Error('GoTrue admin user response missing valid UUID.');
    }

    try {
      runRemoteSql(
        cli,
        args.ref,
        `insert into relay_private.admins (id) values ('${uid}') on conflict (id) do nothing;`,
      );
    } catch (dbErr) {
      await fetch(`${baseUrl}/auth/v1/admin/users/${uid}`, {
        method: 'DELETE',
        redirect: 'error',
        headers: { apikey: secretKey },
      }).catch(() => {});
      throw dbErr;
    }

    console.log(`Admin ready: sub=${uid}; enroll TOTP inside the Admin Panel on first sign-in`);
  } catch (err) {
    throw new Error(sanitizeSecretError(err, sensitive));
  }
}

const isCli =
  process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (isCli) {
  main().catch((err) => {
    console.error(`Error: ${err instanceof Error ? err.message : String(err)}`);
    process.exit(1);
  });
}
