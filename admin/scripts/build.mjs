#!/usr/bin/env node
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mkdir, readFile, rm, writeFile } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import * as esbuild from 'esbuild';

const adminDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const srcDir = path.join(adminDir, 'src');
const distDir = path.join(adminDir, 'dist');

export const CSP_META_CONTENT =
  "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; connect-src 'self' https://*.supabase.co; base-uri 'none'; form-action 'none'";

function sriSha384(buf) {
  return 'sha384-' + createHash('sha384').update(buf).digest('base64');
}

export async function buildAdminDist() {
  await rm(distDir, { recursive: true, force: true });
  await mkdir(distDir, { recursive: true });

  const jsOut = path.join(distDir, 'app.js');
  const cssOut = path.join(distDir, 'app.css');

  await esbuild.build({
    entryPoints: [path.join(srcDir, 'main.ts')],
    outfile: jsOut,
    bundle: true,
    format: 'esm',
    platform: 'browser',
    target: 'es2022',
    minify: false,
    sourcemap: false,
    legalComments: 'none',
    logLevel: 'silent',
  });

  await esbuild.build({
    entryPoints: [path.join(srcDir, 'styles.css')],
    outfile: cssOut,
    bundle: true,
    minify: false,
    sourcemap: false,
    logLevel: 'silent',
  });

  const [jsBuf, cssBuf] = await Promise.all([readFile(jsOut), readFile(cssOut)]);
  const jsSri = sriSha384(jsBuf);
  const cssSri = sriSha384(cssBuf);

  const html = [
    '<!doctype html>',
    '<html lang="en">',
    '<head>',
    '<meta charset="utf-8">',
    '<meta name="viewport" content="width=device-width, initial-scale=1">',
    '<meta name="referrer" content="no-referrer">',
    `<meta http-equiv="Content-Security-Policy" content="${CSP_META_CONTENT}">`,
    '<title>Relay SMS v2 Admin</title>',
    `<link rel="stylesheet" href="./app.css" integrity="${cssSri}" crossorigin="anonymous">`,
    '</head>',
    '<body>',
    '<div id="app"></div>',
    '<noscript>JavaScript is required to run the Relay SMS v2 Admin Panel.</noscript>',
    `<script type="module" src="./app.js" integrity="${jsSri}" crossorigin="anonymous"></script>`,
    '</body>',
    '</html>',
    '',
  ].join('\n');

  const htmlOut = path.join(distDir, 'index.html');
  await writeFile(htmlOut, html, 'utf8');
  await writeFile(path.join(distDir, 'config.json'), '{"configured":false}\n', 'utf8');

  // Self-verify built output
  assert(!html.includes("'unsafe-inline'"), 'CSP must never allow unsafe-inline');
  assert(!/<style[\s>]/i.test(html), 'No inline <style> allowed');
  assert(!/<script(?![^>]*\bsrc=)/i.test(html), 'No inline <script> allowed');
  assert(html.includes(`integrity="${cssSri}"`), 'Missing CSS SRI digest');
  assert(html.includes(`integrity="${jsSri}"`), 'Missing JS SRI digest');

  return { distDir, jsOut, cssOut, htmlOut, jsSri, cssSri };
}

const isCli =
  process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (isCli) {
  const res = await buildAdminDist();
  console.log(`Built admin/dist cleanly:`);
  console.log(`  index.html -> ${res.htmlOut}`);
  console.log(`  app.js     -> ${res.jsSri}`);
  console.log(`  app.css    -> ${res.cssSri}`);
}
