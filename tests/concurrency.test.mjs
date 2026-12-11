import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { pgRaceAvailable, pgRaceSkipReason, startPgRaceHarness } from './pg_test_harness.mjs';

test(
  'native PostgreSQL: two sessions concurrently acknowledge the same blob',
  {
    skip: pgRaceAvailable ? false : pgRaceSkipReason,
    timeout: 30000,
  },
  async () => {
    const pg = startPgRaceHarness({ suiteTag: 'conc', localPort: 55432 });
    try {
      pg.run(readFileSync(new URL('../backend/supabase/migrations/202612070001_controls.sql', import.meta.url), 'utf8'));
      pg.run(
        "insert into relay_private.installations values(repeat('1',32),'sender','S',decode(repeat('aa',32),'hex'),false),(repeat('2',32),'receiver','R',decode(repeat('bb',32),'hex'),false);insert into relay_private.mailbox values(repeat('3',32),repeat('1',32),repeat('2',32),'msg',decode('02'||repeat('00',217),'hex'),repeat('4',32),now());",
      );
      const ack = "select public.relay_access_control('ack',jsonb_build_object('id',repeat('3',32)),repeat('bb',32))->>'status';";
      const first = pg.session('begin;' + ack + "select 'first_done';");
      await pg.until(() => first.output().includes('first_done'), 'first ack', 5000);
      const second = pg.session("set application_name='relay_second_ack';" + ack);
      second.proc.stdin.end();
      await pg.until(pg.blocked('relay_second_ack'), 'second ack blocked', 5000);
      first.proc.stdin.end('commit;\n');
      assert.deepEqual(await Promise.all([first.done, second.done]), [0, 0]);
      assert.match(first.output(), /^200$/m);
      assert.equal(second.output().trim(), '200');
      assert.equal(pg.run('select count(*) from relay_private.mailbox'), '0');
    } finally {
      pg.close();
    }
  },
);
