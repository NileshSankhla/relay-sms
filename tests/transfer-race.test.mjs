import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { pgRaceAvailable, pgRaceSkipReason, startPgRaceHarness } from './pg_test_harness.mjs';

const mig = (f) => readFileSync(new URL(`../backend/supabase/migrations/${f}`, import.meta.url), 'utf8');
const S = '1'.repeat(32);
const R = '2'.repeat(32);
const HS = 'aa'.repeat(32);
const HR = 'bb'.repeat(32);
const blob = (n) => `'02' || repeat('00', ${n - 1})`;
const send = (hash, to, kind, client, n = 300) =>
  `select public.relay_transfer('send', jsonb_build_object('to','${to}','kind','${kind}','client_msg_id','${client}','blob',${blob(n)}), '${hash}')->>'status';`;

test(
  'native PostgreSQL: send races (duplicate id, revoke, queue cap)',
  {
    skip: pgRaceAvailable ? false : pgRaceSkipReason,
    timeout: 90000,
  },
  async (t) => {
    const pg = startPgRaceHarness({ suiteTag: 'race', localPort: 55433 });
    const reset = () =>
      pg.run(`
        truncate relay_private.mailbox, relay_private.sent_ids, relay_private.controls, relay_private.audit, relay_private.budgets;
        update relay_private.installations set revoked=false, credential_hash=decode(case id when '${S}' then '${HS}' else '${HR}' end,'hex');
        update relay_private.routes set active=true;`);
    try {
      pg.run(mig('202612070001_controls.sql'));
      pg.run(mig('202612070003_transfer.sql'));
      pg.run(`insert into relay_private.admins values ('00000000-0000-4000-8000-000000000001');
        insert into relay_private.installations values ('${S}','sender','S',decode('${HS}','hex'),false),('${R}','receiver','R',decode('${HR}','hex'),false);
        insert into relay_private.routes values ('${S}','${R}',true);`);

      await t.test('two sessions send the same client_msg_id: one row, both succeed', async () => {
        reset();
        const dup = '9'.repeat(32);
        const first = pg.session('begin;' + send(HS, R, 'msg', dup) + "select 'first_done';");
        await pg.until(() => first.output().includes('first_done'), 'first send');
        const second = pg.session("set application_name='relay_dup_send';" + send(HS, R, 'msg', dup));
        second.proc.stdin.end();
        await pg.until(pg.blocked('relay_dup_send'), 'second send blocked');
        first.proc.stdin.end('commit;\n');
        assert.deepEqual(await Promise.all([first.done, second.done]), [0, 0]);
        assert.match(first.output(), /^200$/m);
        assert.equal(second.output().trim(), '200');
        assert.equal(pg.run('select count(*) from relay_private.mailbox'), '1');
        assert.equal(pg.run('select count(*) from relay_private.sent_ids'), '1');
      });

      await t.test('revoke versus send, send first: the revoke waits, then removes the new blob', async () => {
        reset();
        const first = pg.session('begin;' + send(HS, R, 'msg', '8'.repeat(32)) + "select 'first_done';");
        await pg.until(() => first.output().includes('first_done'), 'send in transaction');
        const revoke = pg.session(`set application_name='relay_revoke';
          select public.relay_access_control('revoke-installation', jsonb_build_object('id','${S}'), null, '00000000-0000-4000-8000-000000000001'::uuid, 'aal2')->>'status';`);
        revoke.proc.stdin.end();
        await pg.until(pg.blocked('relay_revoke'), 'revoke blocked by in-flight send');
        first.proc.stdin.end('commit;\n');
        assert.deepEqual(await Promise.all([first.done, revoke.done]), [0, 0]);
        assert.equal(pg.run('select count(*) from relay_private.mailbox'), '0', 'no blob from a revoked sender survives');
        assert.equal(pg.run(send(HS, R, 'msg', '7'.repeat(32))), '401');
      });

      await t.test('revoke versus send, revoke first: the send waits and is refused', async () => {
        reset();
        const revoke = pg.session(
          `begin; select public.relay_access_control('revoke-installation', jsonb_build_object('id','${S}'), null, '00000000-0000-4000-8000-000000000001'::uuid, 'aal2')->>'status'; select 'revoke_done';`,
        );
        await pg.until(() => revoke.output().includes('revoke_done'), 'revoke in transaction');
        const late = pg.session(`set application_name='relay_late_send';` + send(HS, R, 'msg', '6'.repeat(32)));
        late.proc.stdin.end();
        await pg.until(pg.blocked('relay_late_send'), 'send blocked by revoke');
        revoke.proc.stdin.end('commit;\n');
        assert.deepEqual(await Promise.all([revoke.done, late.done]), [0, 0]);
        assert.equal(late.output().trim(), '401');
        assert.equal(pg.run('select count(*) from relay_private.mailbox'), '0');
      });

      await t.test('queue cap: two concurrent sends at 199 rows yield exactly one success', async () => {
        reset();
        pg.run(`insert into relay_private.mailbox(id,src,dst,kind,blob,client_msg_id)
          select lpad(to_hex(g),32,'0'),'${S}','${R}','msg',decode('02'||repeat('00',217),'hex'),lpad(to_hex(g+100000),32,'0') from generate_series(1,199) g;`);
        const first = pg.session('begin;' + send(HS, R, 'msg', '5'.repeat(32)) + "select 'first_done';");
        await pg.until(() => first.output().includes('first_done'), 'first at cap');
        const second = pg.session(`set application_name='relay_cap_send';` + send(HS, R, 'msg', '4'.repeat(32)));
        second.proc.stdin.end();
        await pg.until(pg.blocked('relay_cap_send'), 'second blocked on recipient lock');
        first.proc.stdin.end('commit;\n');
        assert.deepEqual(await Promise.all([first.done, second.done]), [0, 0]);
        const statuses = [first.output().match(/^(200|429)$/m)[0], second.output().trim()].sort();
        assert.deepEqual(statuses, ['200', '429']);
        assert.equal(pg.run('select count(*) from relay_private.mailbox'), '200');
      });

      await t.test('opposite-direction sends do not deadlock', async () => {
        reset();
        const a = pg.session('begin;' + send(HS, R, 'msg', '3'.repeat(32)) + "select 'a_done';");
        await pg.until(() => a.output().includes('a_done'), 'a');
        const b = pg.session(send(HR, S, 'window', '2'.repeat(32), 187));
        b.proc.stdin.end();
        await b.done;
        assert.equal(b.output().trim(), '200');
        a.proc.stdin.end('commit;\n');
        await a.done;
        assert.equal(pg.run('select count(*) from relay_private.mailbox'), '2');
      });
    } finally {
      pg.close();
    }
  },
);
