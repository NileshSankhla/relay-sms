#!/usr/bin/env node
/**
 * Relay SMS v2 — Local HTTPS Admin Panel Server
 *
 * Serves admin/dist/ over HTTPS on https://127.0.0.1:4173 (or --port <n>)
 * with strict CSP, frame-ancestors 'none', and Cache-Control: no-store.
 *
 * TLS certificate & private key are stored strictly outside the repository in
 * ~/.secrets/relaysms-admin-local-cert.pem and ~/.secrets/relaysms-admin-local-key.pem (0600).
 *
 * Usage:
 *   node scripts/dev/start_admin.mjs [--port 4173] [--ref <staging-project-ref>] [--url https://...] [--key sb_publishable_...]
 */
import { execFileSync } from 'node:child_process';
import { chmodSync, existsSync, mkdirSync, readdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { readFile } from 'node:fs/promises';
import https from 'node:https';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const REF_RE = /^[a-z0-9]{20}$/;

export const DEFAULT_HOST = '127.0.0.1';
export const DEFAULT_PORT = 4173;

export const SERVER_CSP =
  "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; font-src 'self'; connect-src 'self' https://*.supabase.co; base-uri 'none'; frame-ancestors 'none'; form-action 'none'";

export const SECURITY_HEADERS = Object.freeze({
  'Content-Security-Policy': SERVER_CSP,
  'X-Frame-Options': 'DENY',
  'Referrer-Policy': 'no-referrer',
  'X-Content-Type-Options': 'nosniff',
  'Cache-Control': 'no-store',
  Pragma: 'no-cache',
  'Permissions-Policy': 'camera=(), microphone=(), geolocation=(), payment=(), usb=()',
});

const STATIC_ROUTES = new Map([
  ['/', { file: 'index.html', contentType: 'text/html; charset=utf-8' }],
  ['/index.html', { file: 'index.html', contentType: 'text/html; charset=utf-8' }],
  ['/app.js', { file: 'app.js', contentType: 'text/javascript; charset=utf-8' }],
  ['/app.css', { file: 'app.css', contentType: 'text/css; charset=utf-8' }],
  ['/favicon.svg', { file: 'favicon.svg', contentType: 'image/svg+xml' }],
  ['/relay-mark.svg', { file: 'relay-mark.svg', contentType: 'image/svg+xml' }],
  ['/relay-mark-light.svg', { file: 'relay-mark-light.svg', contentType: 'image/svg+xml' }],
  [
    '/fonts/red-hat-display-latin.woff2',
    { file: 'fonts/red-hat-display-latin.woff2', contentType: 'font/woff2' },
  ],
  [
    '/fonts/red-hat-display-latin-ext.woff2',
    { file: 'fonts/red-hat-display-latin-ext.woff2', contentType: 'font/woff2' },
  ],
  [
    '/fonts/commissioner-latin.woff2',
    { file: 'fonts/commissioner-latin.woff2', contentType: 'font/woff2' },
  ],
  [
    '/fonts/commissioner-latin-ext.woff2',
    { file: 'fonts/commissioner-latin-ext.woff2', contentType: 'font/woff2' },
  ],
  [
    '/fonts/jetbrains-mono-latin.woff2',
    { file: 'fonts/jetbrains-mono-latin.woff2', contentType: 'font/woff2' },
  ],
  [
    '/fonts/jetbrains-mono-latin-ext.woff2',
    { file: 'fonts/jetbrains-mono-latin-ext.woff2', contentType: 'font/woff2' },
  ],
]);

export function parseStartArgs(argv) {
  const out = { port: DEFAULT_PORT, ref: null, url: null, key: null, help: false };
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--help' || arg === '-h') {
      out.help = true;
    } else if (arg === '--port') {
      const raw = argv[++i] ?? '';
      const port = Number(raw);
      if (!Number.isInteger(port) || port < 1 || port > 65535) {
        throw new Error(`Invalid --port value: ${raw}`);
      }
      out.port = port;
    } else if (arg === '--ref') {
      out.ref = argv[++i] ?? null;
    } else if (arg === '--url') {
      out.url = argv[++i] ?? null;
    } else if (arg === '--key') {
      out.key = argv[++i] ?? null;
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
    // Fall through to npx cache scan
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

export function validateSupabaseUrl(raw) {
  if (!raw || typeof raw !== 'string') return null;
  try {
    const u = new URL(raw.trim());
    if (u.protocol !== 'https:' || !u.hostname || u.search || u.hash || u.username || u.password) {
      return null;
    }
    return u.origin;
  } catch {
    return null;
  }
}

export function ensureLocalTlsFiles(secretsDir = path.join(os.homedir(), '.secrets')) {
  mkdirSync(secretsDir, { recursive: true, mode: 0o700 });
  chmodSync(secretsDir, 0o700);

  const certPath = path.join(secretsDir, 'relaysms-admin-local-cert.pem');
  const keyPath = path.join(secretsDir, 'relaysms-admin-local-key.pem');

  const hasBoth =
    existsSync(certPath) &&
    existsSync(keyPath) &&
    statSync(certPath).size > 0 &&
    statSync(keyPath).size > 0;

  if (!hasBoth) {
    execFileSync(
      'openssl',
      [
        'req',
        '-x509',
        '-newkey',
        'rsa:2048',
        '-nodes',
        '-sha256',
        '-days',
        '365',
        '-subj',
        '/CN=127.0.0.1',
        '-addext',
        'subjectAltName=IP:127.0.0.1,DNS:localhost',
        '-keyout',
        keyPath,
        '-out',
        certPath,
      ],
      { stdio: ['ignore', 'pipe', 'pipe'] },
    );
  }

  chmodSync(keyPath, 0o600);
  chmodSync(certPath, 0o600);
  return { certPath, keyPath };
}

export function loadOrPreloadRuntimeConfig({ args, env = process.env, adminDir }) {
  const localConfigPath = path.join(adminDir, 'config.local.json');

  if (args.ref) {
    if (!REF_RE.test(args.ref)) {
      throw new Error('Invalid --ref (expected 20 lowercase alphanumeric chars).');
    }
    const cli = resolveSupabaseCli(env);
    const out = execFileSync(
      cli,
      ['projects', 'api-keys', `--remote=${args.ref}`, '--reveal', '-o', 'json'],
      { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 2 * 1024 * 1024 },
    );
    const keys = JSON.parse(out);
    const publishableKey = keys.find((k) => k.type === 'publishable')?.api_key || null;
    if (!publishableKey) {
      throw new Error('Could not find publishable API key for target project.');
    }
    const supabaseUrl = `https://${args.ref}.supabase.co`;
    const config = { supabaseUrl, publishableKey };
    writeFileSync(localConfigPath, JSON.stringify(config, null, 2) + '\n', { mode: 0o600 });
    chmodSync(localConfigPath, 0o600);
    return { configured: true, ...config };
  }

  let fileConfig = null;
  if (existsSync(localConfigPath)) {
    const parsed = JSON.parse(readFileSync(localConfigPath, 'utf8'));
    if (parsed && typeof parsed === 'object') {
      for (const forbidden of ['secretKey', 'serviceRoleKey', 'sb_secret', 'password', 'jwt']) {
        if (forbidden in parsed) {
          throw new Error(`Refusing ${localConfigPath}: secret field "${forbidden}" is forbidden.`);
        }
      }
      fileConfig = {
        supabaseUrl: typeof parsed.supabaseUrl === 'string' ? parsed.supabaseUrl : '',
        publishableKey: typeof parsed.publishableKey === 'string' ? parsed.publishableKey : '',
      };
    }
  }

  const rawUrl = args.url ?? env.RELAY_SUPABASE_URL ?? env.SUPABASE_URL ?? fileConfig?.supabaseUrl ?? '';
  const rawKey =
    args.key ?? env.RELAY_PUBLISHABLE_KEY ?? env.SUPABASE_PUBLISHABLE_KEY ?? fileConfig?.publishableKey ?? '';

  if (rawUrl || rawKey) {
    const validUrl = validateSupabaseUrl(rawUrl);
    if (!validUrl) {
      throw new Error('Configured Supabase URL must be a valid https:// origin without query or hash.');
    }
    if (!rawKey.trim()) {
      throw new Error('Supabase publishable key is required when Supabase URL is configured.');
    }
    return { configured: true, supabaseUrl: validUrl, publishableKey: rawKey.trim() };
  }

  return { configured: false };
}

export function createRequestHandler({ distDir, runtimeConfig }) {
  return async (req, res) => {
    const method = req.method ?? 'GET';
    if (method !== 'GET' && method !== 'HEAD') {
      res.writeHead(405, { ...SECURITY_HEADERS, 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('Method Not Allowed');
      return;
    }

    const reqUrl = new URL(req.url ?? '/', 'https://127.0.0.1');
    const pathname = reqUrl.pathname;

    if (pathname === '/config.json') {
      const payload = JSON.stringify(
        runtimeConfig.configured
          ? {
              configured: true,
              supabaseUrl: runtimeConfig.supabaseUrl,
              publishableKey: runtimeConfig.publishableKey,
            }
          : { configured: false },
      );
      res.writeHead(200, {
        ...SECURITY_HEADERS,
        'Content-Type': 'application/json; charset=utf-8',
      });
      if (method === 'HEAD') res.end();
      else res.end(payload);
      return;
    }

    const staticEntry = STATIC_ROUTES.get(pathname);
    if (!staticEntry) {
      res.writeHead(404, { ...SECURITY_HEADERS, 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('Not Found');
      return;
    }

    try {
      const fullPath = path.join(distDir, staticEntry.file);
      const body = await readFile(fullPath);
      res.writeHead(200, {
        ...SECURITY_HEADERS,
        'Content-Type': staticEntry.contentType,
      });
      if (method === 'HEAD') res.end();
      else res.end(body);
    } catch {
      res.writeHead(500, { ...SECURITY_HEADERS, 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('Admin bundle not built. Run: node admin/scripts/build.mjs');
    }
  };
}

export async function startAdminServer(options = {}) {
  const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
  const adminDir = options.adminDir ?? path.join(repoRoot, 'admin');
  const distDir = options.distDir ?? path.join(adminDir, 'dist');

  if (!existsSync(path.join(distDir, 'index.html'))) {
    throw new Error(`Missing ${path.join(distDir, 'index.html')}. Run: node admin/scripts/build.mjs`);
  }

  const args = options.args ?? { port: DEFAULT_PORT, ref: null, url: null, key: null, help: false };
  const runtimeConfig =
    options.runtimeConfig ?? loadOrPreloadRuntimeConfig({ args, env: options.env ?? process.env, adminDir });
  const { certPath, keyPath } = ensureLocalTlsFiles(options.secretsDir);
  const [cert, key] = await Promise.all([readFile(certPath), readFile(keyPath)]);

  const handler = createRequestHandler({ distDir, runtimeConfig });
  const server = https.createServer({ cert, key }, handler);

  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(args.port, DEFAULT_HOST, () => {
      server.removeListener('error', reject);
      resolve();
    });
  });

  const addr = server.address();
  const port = typeof addr === 'object' && addr ? addr.port : args.port;
  const origin = `https://${DEFAULT_HOST}:${port}`;
  return { server, origin, port, runtimeConfig };
}

async function main() {
  const args = parseStartArgs(process.argv.slice(2));
  if (args.help) {
    console.log(
      'Usage: node scripts/dev/start_admin.mjs [--port 4173] [--ref <project-ref>] [--url https://...] [--key sb_publishable_...]',
    );
    return;
  }

  const portFromEnv = process.env.RELAY_ADMIN_PORT ? Number(process.env.RELAY_ADMIN_PORT) : null;
  if (!process.argv.includes('--port') && portFromEnv && Number.isInteger(portFromEnv)) {
    args.port = portFromEnv;
  }

  const { server, origin, runtimeConfig } = await startAdminServer({ args });
  console.log(`Relay SMS v2 Admin Panel listening on ${origin}`);
  console.log(`ADMIN_ORIGIN=${origin}`);
  console.log(
    runtimeConfig.configured
      ? `Runtime target: ${runtimeConfig.supabaseUrl} (publishable key loaded)`
      : 'Runtime target: not preconfigured (enter Supabase URL & publishable key in browser)',
  );

  const shutdown = () => {
    server.close(() => process.exit(0));
  };
  process.on('SIGINT', shutdown);
  process.on('SIGTERM', shutdown);
}

const isCli =
  process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (isCli) {
  main().catch((err) => {
    console.error(`Error: ${err instanceof Error ? err.message : String(err)}`);
    process.exit(1);
  });
}
