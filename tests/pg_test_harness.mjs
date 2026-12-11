import { execFileSync, spawn, spawnSync } from 'node:child_process';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';

export const pgBin = (name) => (process.env.PG_BIN ? join(process.env.PG_BIN, name) : name);

const hasCmd = (name) => spawnSync(pgBin(name), ['--version'], { stdio: 'ignore' }).status === 0;
const remoteHost = process.env.RELAY_TEST_PGHOST?.trim() || '';
const hasRemoteService = Boolean(remoteHost) && hasCmd('psql');
const hasLocalPostgres = ['initdb', 'pg_ctl', 'psql'].every(hasCmd);

export const pgRaceAvailable = hasRemoteService || hasLocalPostgres;
export const pgRaceSkipReason = pgRaceAvailable
  ? false
  : 'NOT VERIFIED: native PostgreSQL (initdb, pg_ctl, psql) or RELAY_TEST_PGHOST with psql required';

/**
 * Starts an isolated PostgreSQL 16 database session harness backed either by
 * a CI/external PostgreSQL 16 service container (`RELAY_TEST_PGHOST`) or by a
 * temporary local `initdb`/`pg_ctl` Unix-socket cluster.
 */
export function startPgRaceHarness({ suiteTag, localPort }) {
  const children = [];
  let tmp = null;
  let started = false;
  let cleanupDb = null;

  const env = { ...process.env };
  let baseArgs;
  let adminArgs = null;

  if (hasRemoteService) {
    const port = process.env.RELAY_TEST_PGPORT?.trim() || '5432';
    const user = process.env.RELAY_TEST_PGUSER?.trim() || 'relay_test';
    if (process.env.RELAY_TEST_PGPASSWORD !== undefined) {
      env.PGPASSWORD = process.env.RELAY_TEST_PGPASSWORD;
    }
    const dbName = `relay_${suiteTag}_${process.pid}_${Math.random().toString(16).slice(2, 8)}`;
    adminArgs = ['-X', '-qAt', '-v', 'ON_ERROR_STOP=1', '-h', remoteHost, '-p', port, '-U', user, '-d', 'postgres'];
    execFileSync(pgBin('psql'), adminArgs, {
      env,
      input: [
        'select pg_advisory_lock(884201);',
        'do $$ begin create role anon; exception when duplicate_object or unique_violation then null; end $$;',
        'do $$ begin create role authenticated; exception when duplicate_object or unique_violation then null; end $$;',
        'do $$ begin create role service_role; exception when duplicate_object or unique_violation then null; end $$;',
        `create database ${dbName};`,
        'select pg_advisory_unlock(884201);',
      ].join('\n'),
      encoding: 'utf8',
      timeout: 15000,
    });
    cleanupDb = dbName;
    baseArgs = ['-X', '-qAt', '-v', 'ON_ERROR_STOP=1', '-h', remoteHost, '-p', port, '-U', user, '-d', dbName];
  } else {
    tmp = mkdtempSync(join(tmpdir(), `relay-${suiteTag}-`));
    const data = join(tmp, 'pg');
    baseArgs = ['-X', '-qAt', '-v', 'ON_ERROR_STOP=1', '-h', tmp, '-p', String(localPort), '-U', 'relay_test', '-d', 'postgres'];
    execFileSync(pgBin('initdb'), ['-D', data, '-U', 'relay_test', '--no-locale', '--auth=trust'], {
      env,
      stdio: 'ignore',
    });
    execFileSync(
      pgBin('pg_ctl'),
      ['-D', data, '-l', join(tmp, 'pg.log'), '-o', `-k ${tmp} -p ${localPort} -c listen_addresses=''`, '-w', 'start'],
      { env, stdio: 'ignore' },
    );
    started = true;
    execFileSync(pgBin('psql'), baseArgs, {
      env,
      input: 'create role anon;create role authenticated;create role service_role;',
      encoding: 'utf8',
      timeout: 5000,
    });
  }

  const run = (sql, timeout = 20000) =>
    execFileSync(pgBin('psql'), baseArgs, { env, input: sql, encoding: 'utf8', timeout }).trim();

  function session(sql) {
    const proc = spawn(pgBin('psql'), baseArgs, { env, stdio: ['pipe', 'pipe', 'pipe'] });
    children.push(proc);
    let output = '';
    proc.stdout.on('data', (chunk) => {
      output += chunk;
    });
    const done = new Promise((resolve) => proc.once('close', (code) => resolve(code)));
    proc.stdin.write(`${sql}\n`);
    return { proc, output: () => output, done };
  }

  async function until(predicate, label = 'condition', timeoutMs = 8000) {
    const deadline = Date.now() + timeoutMs;
    while (!predicate()) {
      if (Date.now() >= deadline) throw Error(`session synchronization timed out: ${label}`);
      await delay(25);
    }
  }

  const blocked = (appName) => () =>
    run(
      `select exists(select from pg_stat_activity where datname = current_database() and application_name='${appName}' and wait_event_type='Lock')`,
    ) === 't';

  function close() {
    for (const child of children) {
      if (child.exitCode === null) child.kill();
    }
    if (started && tmp) {
      try {
        execFileSync(pgBin('pg_ctl'), ['-D', join(tmp, 'pg'), '-m', 'immediate', '-w', 'stop'], {
          env,
          stdio: 'ignore',
        });
      } catch {}
    }
    if (tmp) {
      rmSync(tmp, { recursive: true, force: true });
    }
    if (cleanupDb && adminArgs) {
      try {
        execFileSync(pgBin('psql'), adminArgs, {
          env,
          input: `drop database if exists ${cleanupDb} with (force);`,
          encoding: 'utf8',
          timeout: 10000,
        });
      } catch {}
    }
  }

  return { run, session, until, blocked, close };
}
