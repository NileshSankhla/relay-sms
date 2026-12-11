import test from 'node:test'
import assert from 'node:assert/strict'
import { execFileSync, spawn, spawnSync } from 'node:child_process'
import { mkdtempSync, readFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'

// Real multi-session PostgreSQL. Creates its own short-lived cluster on a private Unix
// socket and accepts no connection string. Needs PG_BIN (initdb, pg_ctl, psql) and must
// not run as root, because PostgreSQL refuses to start as root.
const bin = name => process.env.PG_BIN ? join(process.env.PG_BIN, name) : name
const available = ['initdb', 'pg_ctl', 'psql'].every(n => spawnSync(bin(n), ['--version']).status === 0)
const mig = f => readFileSync(new URL(`../backend/supabase/migrations/${f}`, import.meta.url), 'utf8')
const S = '1'.repeat(32), R = '2'.repeat(32), HS = 'aa'.repeat(32), HR = 'bb'.repeat(32)
const blob = n => `'02' || repeat('00', ${n - 1})`
const send = (hash, to, kind, client, n = 300) =>
  `select public.relay_transfer('send', jsonb_build_object('to','${to}','kind','${kind}','client_msg_id','${client}','blob',${blob(n)}), '${hash}')->>'status';`

test('native PostgreSQL: send races (duplicate id, revoke, queue cap)', {
  skip: available ? false : 'NOT VERIFIED: native initdb, pg_ctl and psql required (and a non-root user)', timeout: 90000,
}, async t => {
  const tmp = mkdtempSync(join(tmpdir(), 'relay-race-'))
  const data = join(tmp, 'pg')
  const args = ['-X', '-qAt', '-v', 'ON_ERROR_STOP=1', '-h', tmp, '-p', '55433', '-U', 'relay_test', '-d', 'postgres']
  const run = sql => execFileSync(bin('psql'), args, { input: sql, encoding: 'utf8', timeout: 20000 }).trim()
  const children = []
  let started = false
  function session(sql) {
    const proc = spawn(bin('psql'), args, { stdio: ['pipe', 'pipe', 'pipe'] })
    children.push(proc)
    let output = ''
    proc.stdout.on('data', c => { output += c })
    const done = new Promise(res => proc.once('close', code => res(code)))
    proc.stdin.write(sql + '\n')
    return { proc, output: () => output, done }
  }
  async function until(predicate, label) {
    const deadline = Date.now() + 8000
    while (!predicate()) {
      if (Date.now() >= deadline) throw Error('session synchronization timed out: ' + label)
      await delay(25)
    }
  }
  const blocked = name => () => run(`select exists(select from pg_stat_activity where application_name='${name}' and wait_event_type='Lock')`) === 't'
  const reset = () => run(`
    truncate relay_private.mailbox, relay_private.sent_ids, relay_private.controls, relay_private.audit, relay_private.budgets;
    update relay_private.installations set revoked=false, credential_hash=decode(case id when '${S}' then '${HS}' else '${HR}' end,'hex');
    update relay_private.routes set active=true;`)
  try {
    execFileSync(bin('initdb'), ['-D', data, '-U', 'relay_test', '--no-locale', '--auth=trust'], { stdio: 'ignore' })
    execFileSync(bin('pg_ctl'), ['-D', data, '-l', join(tmp, 'pg.log'), '-o', `-k ${tmp} -p 55433 -c listen_addresses=''`, '-w', 'start'], { stdio: 'ignore' })
    started = true
    run('create role anon;create role authenticated;create role service_role;')
    run(mig('202612070001_controls.sql'))
    run(mig('202612070003_transfer.sql'))
    run(`insert into relay_private.admins values ('00000000-0000-4000-8000-000000000001');
      insert into relay_private.installations values ('${S}','sender','S',decode('${HS}','hex'),false),('${R}','receiver','R',decode('${HR}','hex'),false);
      insert into relay_private.routes values ('${S}','${R}',true);`)

    await t.test('two sessions send the same client_msg_id: one row, both succeed', async () => {
      reset()
      const dup = '9'.repeat(32)
      const first = session('begin;' + send(HS, R, 'msg', dup) + "select 'first_done';")
      await until(() => first.output().includes('first_done'), 'first send')
      const second = session("set application_name='relay_dup_send';" + send(HS, R, 'msg', dup))
      second.proc.stdin.end()
      await until(blocked('relay_dup_send'), 'second send blocked')
      first.proc.stdin.end('commit;\n')
      assert.deepEqual(await Promise.all([first.done, second.done]), [0, 0])
      assert.match(first.output(), /^200$/m)
      assert.equal(second.output().trim(), '200')
      assert.equal(run('select count(*) from relay_private.mailbox'), '1')
      assert.equal(run('select count(*) from relay_private.sent_ids'), '1')
    })

    await t.test('revoke versus send, send first: the revoke waits, then removes the new blob', async () => {
      reset()
      const first = session('begin;' + send(HS, R, 'msg', '8'.repeat(32)) + "select 'first_done';")
      await until(() => first.output().includes('first_done'), 'send in transaction')
      const revoke = session(`set application_name='relay_revoke';
        select public.relay_access_control('revoke-installation', jsonb_build_object('id','${S}'), null, '00000000-0000-4000-8000-000000000001'::uuid, 'aal2')->>'status';`)
      revoke.proc.stdin.end()
      await until(blocked('relay_revoke'), 'revoke blocked by in-flight send')
      first.proc.stdin.end('commit;\n')
      assert.deepEqual(await Promise.all([first.done, revoke.done]), [0, 0])
      assert.equal(run('select count(*) from relay_private.mailbox'), '0', 'no blob from a revoked sender survives')
      assert.equal(run(send(HS, R, 'msg', '7'.repeat(32))), '401')
    })

    await t.test('revoke versus send, revoke first: the send waits and is refused', async () => {
      reset()
      const revoke = session(`begin; select public.relay_access_control('revoke-installation', jsonb_build_object('id','${S}'), null, '00000000-0000-4000-8000-000000000001'::uuid, 'aal2')->>'status'; select 'revoke_done';`)
      await until(() => revoke.output().includes('revoke_done'), 'revoke in transaction')
      const late = session(`set application_name='relay_late_send';` + send(HS, R, 'msg', '6'.repeat(32)))
      late.proc.stdin.end()
      await until(blocked('relay_late_send'), 'send blocked by revoke')
      revoke.proc.stdin.end('commit;\n')
      assert.deepEqual(await Promise.all([revoke.done, late.done]), [0, 0])
      assert.equal(late.output().trim(), '401')
      assert.equal(run('select count(*) from relay_private.mailbox'), '0')
    })

    await t.test('queue cap: two concurrent sends at 199 rows yield exactly one success', async () => {
      reset()
      run(`insert into relay_private.mailbox(id,src,dst,kind,blob,client_msg_id)
        select lpad(to_hex(g),32,'0'),'${S}','${R}','msg',decode('02'||repeat('00',217),'hex'),lpad(to_hex(g+100000),32,'0') from generate_series(1,199) g;`)
      const first = session('begin;' + send(HS, R, 'msg', '5'.repeat(32)) + "select 'first_done';")
      await until(() => first.output().includes('first_done'), 'first at cap')
      const second = session(`set application_name='relay_cap_send';` + send(HS, R, 'msg', '4'.repeat(32)))
      second.proc.stdin.end()
      await until(blocked('relay_cap_send'), 'second blocked on recipient lock')
      first.proc.stdin.end('commit;\n')
      assert.deepEqual(await Promise.all([first.done, second.done]), [0, 0])
      const statuses = [first.output().match(/^(200|429)$/m)[0], second.output().trim()].sort()
      assert.deepEqual(statuses, ['200', '429'])
      assert.equal(run('select count(*) from relay_private.mailbox'), '200')
    })

    await t.test('opposite-direction sends do not deadlock', async () => {
      reset()
      const a = session('begin;' + send(HS, R, 'msg', '3'.repeat(32)) + "select 'a_done';")
      await until(() => a.output().includes('a_done'), 'a')
      const b = session(send(HR, S, 'window', '2'.repeat(32), 187))
      b.proc.stdin.end()
      await b.done                                    // must finish without waiting for a
      assert.equal(b.output().trim(), '200')
      a.proc.stdin.end('commit;\n')
      await a.done
      assert.equal(run('select count(*) from relay_private.mailbox'), '2')
    })
  } finally {
    for (const child of children) if (child.exitCode === null) child.kill()
    if (started) execFileSync(bin('pg_ctl'), ['-D', data, '-m', 'immediate', '-w', 'stop'], { stdio: 'ignore' })
    rmSync(tmp, { recursive: true, force: true })
  }
})
