import { mkdtempSync, rmSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import * as esbuild from 'esbuild';

const adminDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const srcDir = path.join(adminDir, 'src');

export async function loadAdminModules(names) {
  const tmpDir = mkdtempSync(path.join(os.tmpdir(), 'relaysms-admin-test-'));
  const entryPoints = {};
  for (const name of names) {
    entryPoints[name] = path.join(srcDir, `${name}.ts`);
  }
  await esbuild.build({
    entryPoints,
    outdir: tmpDir,
    bundle: true,
    format: 'esm',
    platform: 'neutral',
    target: 'es2022',
    logLevel: 'silent',
  });

  const mods = {};
  for (const name of names) {
    mods[name] = await import(pathToFileURL(path.join(tmpDir, `${name}.js`)).href);
  }
  return {
    mods,
    cleanup() {
      rmSync(tmpDir, { recursive: true, force: true });
    },
  };
}
