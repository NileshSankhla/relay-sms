import test from 'node:test'
import assert from 'node:assert/strict'
import { createHash, randomBytes } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import { PGlite } from '@electric-sql/pglite'
import { pgcrypto } from '@electric-sql/pglite/contrib/pgcrypto'
import { createHandler } from '../backend/supabase/functions/relay/handler.mjs'

const table = JSON.parse(await readFile(new URL('../fixtures/relay-conformance.json', import.meta.url), 'utf8'))
const id = n => n.toString(16).padStart(32, '0')
const admin = '00000000-0000-4000-8000-000000000001'
const sha = b => createHash('sha256').update(b).digest()
const blobHex = (firstByte, n) => firstByte + 'ab'.repeat(n - 1)

async function harness(t) {
  const db = new PGlite({ extensions: { pgcrypto } })
  t.after(() => db.close())
  await db.exec('create role anon;create role authenticated;create role service_role;')
  for (const f of ['202612070001_controls', '202612070003_transfer', '202612090001_drop_stale_push_token', '202612120001_invite_and_deploy_fixes']) {
    await db.exec(await readFile(new URL(`../backend/supabase/migrations/${f}.sql`, import.meta.url), 'utf8'))
  }
  const actors = { S: id(1), R: id(2), R2: id(3) }
  const raw = Object.fromEntries(Object.values(actors).map(x => [x, randomBytes(32)]))
  const bearer = who => raw[actors[who]].toString('base64url')
  await db.query('insert into relay_private.admins values ($1)', [admin])
  for (const [k, role] of [['S', 'sender'], ['R', 'receiver'], ['R2', 'receiver']]) {
    await db.query('insert into relay_private.installations values ($1,$2,$3,$4,false)', [actors[k], role, k, sha(raw[actors[k]])])
  }
  const database = {
    call: async p => (await db.query('select public.relay_access_control($1,$2,$3,$4,$5,$6) r', [p.op, p.body, p.digest_hex, p.admin_id, p.aal, p.trusted_ip])).rows[0].r,
    transfer: async p => (await db.query('select public.relay_transfer($1,$2,$3,$4) r', [p.op, p.body, p.digest_hex, p.trusted_ip])).rows[0].r,
  }
  const handler = createHandler({
    database,
    adminOrigin: 'https://panel.invalid',
    verifyAdmin: async () => ({ id: admin, aal: 'aal2' }),
  })
  const post = (path, who, body) => handler(new Request('https://local.invalid/v2/' + path, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + (who === 'ADMIN' ? 'tok' : bearer(who)) },
    body: JSON.stringify(body),
  }))
  let n = 0
  const cmid = () => id(++n)
  const activateSR = async () => {
    await db.query('insert into relay_private.routes values ($1,$2,true) on conflict (sender,receiver) do update set active=true', [actors.S, actors.R])
  }
  return { db, actors, handler, database, post, cmid, activateSR }
}

test('conformance: direction and active route', async t => {
  for (const row of table.direction_and_route) {
    await t.test(row.name, async sub => {
      const h = await harness(sub)
      if (row.route_active) await h.activateSR()
      const res = await h.post('mailbox/send', row.actor, {
        to: h.actors[row.to], kind: row.kind, client_msg_id: h.cmid(), blob: blobHex('02', row.bytes),
      })
      assert.equal(res.status, row.expect_status)
    })
  }
})

test('conformance: size and framing edges', async t => {
  const h = await harness(t)
  await h.activateSR()
  for (const row of table.size_and_framing) {
    const res = await h.post('mailbox/send', row.actor, {
      to: h.actors[row.to], kind: row.kind, client_msg_id: h.cmid(), blob: blobHex(row.first_byte, row.bytes),
    })
    assert.equal(res.status, row.expect_status, row.name)
  }
})

test('conformance: per-kind TTL boundaries', async t => {
  for (const row of table.ttl) {
    await t.test(row.name, async sub => {
      const h = await harness(sub)
      await h.activateSR()
      const send = await h.post('mailbox/send', row.actor, {
        to: h.actors[row.to], kind: row.kind, client_msg_id: h.cmid(), blob: blobHex('02', row.bytes),
      })
      assert.equal(send.status, 200)
      const before = await (await h.post('mailbox/list', row.to, {})).json()
      assert.equal(before.blobs.length, 1)
      const blobId = before.blobs[0].id
      await h.db.query("update relay_private.mailbox set created_at = statement_timestamp() - ($1::bigint * interval '1 millisecond') where id = $2", [row.age_ms, blobId])
      const listed = await (await h.post('mailbox/list', row.to, {})).json()
      assert.equal(listed.blobs.some(b => b.id === blobId), row.expect_listed)
      const fetched = await h.post('mailbox/fetch', row.to, { id: blobId })
      assert.equal(fetched.status, row.expect_fetch_status)
    })
  }
})

test('conformance: recipient queue cap, expiry occupancy and cleanup recovery', async t => {
  const h = await harness(t)
  await h.activateSR()
  await h.db.query(`insert into relay_private.mailbox(id,src,dst,kind,blob,client_msg_id)
    select lpad(to_hex(g),32,'0'),$1,$2,'msg',decode('02'||repeat('ab',217),'hex'),lpad(to_hex(g+10000),32,'0')
    from generate_series(1,$3) g`, [h.actors.S, h.actors.R, table.queue_cap.cap])
  const atCap = await h.post('mailbox/send', 'S', { to: h.actors.R, kind: 'msg', client_msg_id: h.cmid(), blob: blobHex('02', 218) })
  assert.equal(atCap.status, table.queue_cap.at_cap_status)
  await h.db.query("update relay_private.mailbox set created_at = statement_timestamp() - ($1::bigint * interval '1 millisecond')", [table.constants.msg_ttl_ms])
  const expiredButUncleaned = await h.post('mailbox/send', 'S', { to: h.actors.R, kind: 'msg', client_msg_id: h.cmid(), blob: blobHex('02', 218) })
  assert.equal(expiredButUncleaned.status, table.queue_cap.at_cap_status)
  await h.db.query('select relay_private.cleanup()')
  const afterCleanup = await h.post('mailbox/send', 'S', { to: h.actors.R, kind: 'msg', client_msg_id: h.cmid(), blob: blobHex('02', 218) })
  assert.equal(afterCleanup.status, 200)
})

test('conformance: idempotency, failure non-recording and dedupe cleanup', async t => {
  const h = await harness(t)
  const cid = h.cmid()
  const payload = { to: h.actors.R, kind: 'msg', client_msg_id: cid, blob: blobHex('02', 218) }
  assert.equal((await h.post('mailbox/send', 'S', payload)).status, 403)
  await h.activateSR()
  assert.equal((await h.post('mailbox/send', 'S', payload)).status, 200)
  assert.equal((await h.post('mailbox/send', 'S', payload)).status, table.idempotency.retry_same_client_msg_id_before_ack_status)
  const mid = (await (await h.post('mailbox/list', 'R', {})).json()).blobs[0].id
  await h.post('mailbox/ack', 'R', { id: mid })
  assert.equal((await h.post('mailbox/send', 'S', payload)).status, table.idempotency.retry_same_client_msg_id_after_ack_status)
  assert.equal((await (await h.post('mailbox/list', 'R', {})).json()).blobs.length, table.idempotency.expect_queued_after_ack_retry)
  await h.db.query("update relay_private.sent_ids set created_at = statement_timestamp() - ($1::bigint * interval '1 millisecond')", [table.constants.dedupe_ttl_ms])
  await h.db.query('select relay_private.cleanup()')
  assert.equal((await h.post('mailbox/send', 'S', payload)).status, 200)
  assert.equal((await (await h.post('mailbox/list', 'R', {})).json()).blobs.length, 1)
})

test('conformance: revoke and unpair behaviors', async t => {
  for (const row of table.revoke_and_unpair) {
    await t.test(row.name, async sub => {
      const h = await harness(sub)
      await h.activateSR()
      assert.equal((await h.post('mailbox/send', 'S', { to: h.actors.R, kind: 'msg', client_msg_id: h.cmid(), blob: blobHex('02', 218) })).status, 200)
      assert.equal((await h.post('mailbox/send', 'R', { to: h.actors.S, kind: 'window', client_msg_id: h.cmid(), blob: blobHex('02', 187) })).status, 200)
      if (row.action === 'revoke') {
        assert.equal((await h.post('admin/revoke-installation', 'ADMIN', { id: h.actors[row.target] })).status, 200)
        assert.equal((await h.post('mailbox/list', row.target, {})).status, row.target_list_status_after)
        const peerList = await (await h.post('mailbox/list', row.peer, {})).json()
        assert.equal(peerList.blobs.length, row.peer_queued_blobs_after)
        assert.ok(peerList.control.some(c => c.type === row.peer_control_type && c.peer === h.actors[row.target]))
        assert.equal((await h.post('mailbox/send', row.target, { to: h.actors[row.peer], kind: 'msg', client_msg_id: h.cmid(), blob: blobHex('02', 218) })).status, row.send_after_from_target_status)
        assert.equal((await h.post('mailbox/send', row.peer, { to: h.actors[row.target], kind: 'window', client_msg_id: h.cmid(), blob: blobHex('02', 187) })).status, row.send_after_to_target_status)
      } else {
        assert.equal((await h.post('admin/unpair', 'ADMIN', { sender: h.actors[row.sender], receiver: h.actors[row.receiver] })).status, 200)
        const sList = await h.post('mailbox/list', row.sender, {})
        const rList = await h.post('mailbox/list', row.receiver, {})
        assert.equal(sList.status, row.sender_list_status_after)
        assert.equal(rList.status, row.receiver_list_status_after)
        const sBody = await sList.json(), rBody = await rList.json()
        assert.equal(sBody.blobs.length + rBody.blobs.length, row.queued_blobs_after)
        assert.ok(sBody.control.some(c => c.type === row.control_type && c.peer === h.actors[row.receiver]))
        assert.ok(rBody.control.some(c => c.type === row.control_type && c.peer === h.actors[row.sender]))
        assert.equal((await h.post('mailbox/send', row.sender, { to: h.actors[row.receiver], kind: 'msg', client_msg_id: h.cmid(), blob: blobHex('02', 218) })).status, row.send_after_status)
      }
    })
  }
})
