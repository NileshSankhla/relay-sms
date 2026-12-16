import test from 'node:test'
import assert from 'node:assert/strict'
import { createHash, randomBytes } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import { PGlite } from '@electric-sql/pglite'
import { pgcrypto } from '@electric-sql/pglite/contrib/pgcrypto'
import { createHandler, fcmErrorCodeOnly, isPermanentFcmTokenRejection } from '../backend/supabase/functions/relay/handler.mjs'

const id = n => n.toString(16).padStart(32, '0')
const [S, S2, R, R2] = [id(1), id(2), id(3), id(4)]
const admin = '00000000-0000-4000-8000-000000000001'
const generic = { error: 'request_failed' }
const raw = Object.fromEntries([S, S2, R, R2].map(x => [x, randomBytes(32)]))
const bearer = x => raw[x].toString('base64url')
const sha = b => createHash('sha256').update(b).digest()
// A synthetic opaque blob: the relay never parses it, it only checks the leading 0x02 and the size.
const blob = n => Buffer.concat([Buffer.from([2]), randomBytes(n - 1)]).toString('hex')
let counter = 1000
const cmid = () => id(++counter)

async function setup(t, { waker = null } = {}) {
  const db = new PGlite({ extensions: { pgcrypto } })
  t.after(() => db.close())
  await db.exec('create role anon;create role authenticated;create role service_role;')
  for (const f of ['202612070001_controls', '202612070003_transfer', '202612090001_drop_stale_push_token', '202612120001_invite_and_deploy_fixes'])
    await db.exec(await readFile(new URL(`../backend/supabase/migrations/${f}.sql`, import.meta.url), 'utf8'))
  await db.query('insert into relay_private.admins values ($1)', [admin])
  for (const [x, role] of [[S, 'sender'], [S2, 'sender'], [R, 'receiver'], [R2, 'receiver']])
    await db.query('insert into relay_private.installations values ($1,$2,$3,$4,false)', [x, role, 'demo', sha(raw[x])])
  await db.query('insert into relay_private.routes values ($1,$2,true)', [S, R])
  await db.query('insert into relay_private.push_tokens values ($1,$2)', [R, 'wake-token-R'])
  const database = {
    async call(p) {
      return (await db.query('select public.relay_access_control($1,$2,$3,$4,$5,$6) r',
        [p.op, p.body, p.digest_hex, p.admin_id, p.aal, p.trusted_ip])).rows[0].r
    },
    async transfer(p) {
      return (await db.query('select public.relay_transfer($1,$2,$3,$4) r',
        [p.op, p.body, p.digest_hex, p.trusted_ip])).rows[0].r
    },
    async dropPushToken(stale) {
      return (await db.query('select public.relay_drop_push_token($1) r', [stale])).rows[0].r
    },
  }
  const wakes = []
  const w = waker ?? { async wake(tok) { wakes.push(tok) } }
  const handler = createHandler({ database, waker: w, adminOrigin: 'https://panel.invalid',
    verifyAdmin: async () => { throw Error('no admin in this suite') } })
  const post = (path, who, body) => handler(new Request('https://local.invalid/v2/mailbox/' + path, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', ...(who ? { Authorization: 'Bearer ' + (who.length === 32 ? bearer(who) : who) } : {}) },
    body: typeof body === 'string' ? body : JSON.stringify(body),
  }))
  const send = (who, to, kind, hex, client = cmid()) => post('send', who, { to, kind, client_msg_id: client, blob: hex })
  const count = async (tbl, where = 'true') => Number((await db.query(`select count(*) n from relay_private.${tbl} where ${where}`)).rows[0].n)
  return { db, handler, post, send, wakes, count, database }
}

test('send, list, fetch, ack round trip; wake is opaque; retry after ack is a no-op', async t => {
  const { post, send, wakes, count, db } = await setup(t)
  const hex = blob(300), client = cmid()
  const res = await send(S, R, 'msg', hex, client)
  assert.equal(res.status, 200)
  assert.deepEqual(await res.json(), { ok: true })      // the wake token never reaches the caller
  assert.deepEqual(wakes, ['wake-token-R'])
  const list = await (await post('list', R, {})).json()
  assert.equal(list.blobs.length, 1)
  assert.deepEqual([list.blobs[0].from, list.blobs[0].kind], [S, 'msg'])
  assert.equal(JSON.stringify(list).includes(hex), false)  // list carries metadata only
  const got = await post('fetch', R, { id: list.blobs[0].id })
  assert.equal(got.status, 200)
  assert.deepEqual(await got.json(), { id: list.blobs[0].id, from: S, kind: 'msg', blob: hex })
  assert.equal((await post('ack', R, { id: list.blobs[0].id })).status, 200)
  assert.equal(await count('mailbox'), 0)
  const again = await send(S, R, 'msg', hex, client)       // retry with the same client_msg_id
  assert.equal(again.status, 200)
  assert.equal(await count('mailbox'), 0, 'idempotency survives acknowledgement')
  assert.equal(wakes.length, 1, 'a duplicate does not wake again')
  assert.equal(await count('sent_ids'), 1)
  // The stored blob is byte-for-byte what was sent.
  const hex2 = blob(218); await send(S, R, 'msg', hex2)
  assert.equal((await db.query("select encode(blob,'hex') h from relay_private.mailbox")).rows[0].h, hex2)
})

test('direction rules: msg and ack sender to receiver, window receiver to sender', async t => {
  const { send, count } = await setup(t)
  assert.equal((await send(R, S, 'msg', blob(300))).status, 403)
  assert.equal((await send(S, R, 'window', blob(187))).status, 403)
  assert.equal((await send(R, S, 'ack', blob(187))).status, 403)
  assert.equal(await count('mailbox'), 0)
  assert.equal((await send(R, S, 'window', blob(187))).status, 200)
  assert.equal((await send(S, R, 'ack', blob(187))).status, 200)
  assert.equal((await send(S, R, 'msg', blob(300))).status, 200)
  assert.equal(await count('mailbox'), 3)
})

test('an approved active route is required, to the right peer, and unknown or revoked targets look the same', async t => {
  const { send, db, count } = await setup(t)
  assert.equal((await send(S, R2, 'msg', blob(300))).status, 403)           // no route
  assert.equal((await send(S2, R, 'msg', blob(300))).status, 403)           // other sender, no route
  assert.equal((await send(S, id(99), 'msg', blob(300))).status, 403)       // unknown target
  await db.query('update relay_private.routes set active=false')
  assert.equal((await send(S, R, 'msg', blob(300))).status, 403)            // route disabled
  assert.equal(await count('mailbox'), 0)
  assert.equal(await count('sent_ids'), 0, 'rejected sends leave no dedupe record')
})

test('size, encoding and framing edges', async t => {
  const { send, post, count } = await setup(t)
  const ok = [['msg', 218], ['msg', 8474], ['window', 187], ['ack', 187]]
  const bad = [['msg', 217], ['msg', 8475], ['window', 186], ['window', 188], ['ack', 188]]
  for (const [kind, n] of ok) {
    const who = kind === 'window' ? R : S, to = kind === 'window' ? S : R
    assert.equal((await send(who, to, kind, blob(n))).status, 200, kind + n)
  }
  const before = await count('mailbox')
  for (const [kind, n] of bad) {
    const who = kind === 'window' ? R : S, to = kind === 'window' ? S : R
    const res = await send(who, to, kind, blob(n))
    assert.equal(res.status, 400, kind + n); assert.deepEqual(await res.json(), generic)
  }
  const first = (n, b0) => b0 + blob(n).slice(2)
  assert.equal((await send(S, R, 'msg', first(300, '01'))).status, 400)     // wrong wrapper byte
  assert.equal((await send(S, R, 'msg', blob(300).toUpperCase())).status, 400)
  assert.equal((await send(S, R, 'msg', blob(300) + 'a')).status, 400)      // odd hex length
  assert.equal((await send(S, R, 'msg', blob(300) + 'zz')).status, 400)
  assert.equal((await post('send', S, { to: R, kind: 'msg', client_msg_id: cmid(), blob: blob(300), extra: 1 })).status, 400)
  assert.equal((await post('send', S, { to: R, kind: 'control', client_msg_id: cmid(), blob: blob(300) })).status, 400)
  assert.equal((await post('send', S, { to: R, kind: 'msg', client_msg_id: 'A'.repeat(32), blob: blob(300) })).status, 400)
  assert.equal(await count('mailbox'), before)
  // Request body ceilings: 17500 bytes accepted for processing, one more is 413.
  const pad = n => '{}'.padEnd(n, ' ')
  assert.equal((await post('send', S, pad(17500))).status, 400)
  assert.equal((await post('send', S, pad(17501))).status, 413)
})

test('queue cap of 200 rows per recipient is exact and frees on acknowledgement', async t => {
  const { send, post, db, count } = await setup(t)
  await db.query(`insert into relay_private.mailbox(id,src,dst,kind,blob,client_msg_id)
    select lpad(to_hex(g),32,'0'),$1,$2,'msg',decode('02'||repeat('00',217),'hex'),lpad(to_hex(g+100000),32,'0')
    from generate_series(1,199) g`, [S, R])
  assert.equal((await send(S, R, 'msg', blob(300))).status, 200)             // the 200th
  const refused = await send(S, R, 'msg', blob(300))
  assert.equal(refused.status, 429)
  assert.equal(await count('sent_ids'), 1, 'a refused send is not recorded and can be retried')
  const first = (await (await post('list', R, {})).json()).blobs[0].id
  await post('ack', R, { id: first })
  assert.equal((await send(S, R, 'msg', blob(300))).status, 200)
})

test('fetch is owner-only, unexpired, on an active route and from a non-revoked source', async t => {
  const { send, post, db } = await setup(t)
  await send(S, R, 'msg', blob(300))
  const mid = (await db.query('select id from relay_private.mailbox')).rows[0].id
  assert.equal((await post('fetch', R2, { id: mid })).status, 404)           // another receiver
  assert.equal((await post('fetch', S, { id: mid })).status, 404)            // the sender cannot read it back
  assert.equal((await post('fetch', R, { id: id(555) })).status, 404)        // absent looks the same
  assert.equal((await post('fetch', R, { id: 'X' })).status, 400)
  await db.query('update relay_private.routes set active=false')
  assert.equal((await post('fetch', R, { id: mid })).status, 404)            // route disabled
  await db.query('update relay_private.routes set active=true')
  assert.equal((await post('fetch', R, { id: mid })).status, 200)
  await db.query("update relay_private.mailbox set created_at=statement_timestamp()-interval '45 minutes'")
  assert.equal((await post('fetch', R, { id: mid })).status, 200)
  assert.equal((await post('list', R, {}).then(r => r.json())).blobs.length, 1)
  await db.query("update relay_private.mailbox set created_at=statement_timestamp()-interval '60 minutes 1 second'")
  assert.equal((await post('fetch', R, { id: mid })).status, 404)            // message TTL is 60 minutes
  assert.equal((await post('list', R, {}).then(r => r.json())).blobs.length, 0)
})

test('authentication: no bearer, junk bearer, revoked device', async t => {
  const { send, post, database, count } = await setup(t)
  assert.equal((await post('send', null, { to: R, kind: 'msg', client_msg_id: cmid(), blob: blob(300) })).status, 401)
  assert.equal((await send('A'.repeat(43), R, 'msg', blob(300))).status, 401)
  const revoke = await database.call({ op: 'revoke-installation', body: { id: S }, admin_id: admin, aal: 'aal2' })
  assert.equal(revoke.status, 200)
  assert.equal((await send(S, R, 'msg', blob(300))).status, 401)
  assert.equal(await count('mailbox'), 0)
  assert.equal((await post('fetch', S, { id: id(1) })).status, 401)
})

test('revoking the sender removes queued blobs; revoking the receiver stops delivery', async t => {
  const { send, post, database, count } = await setup(t)
  await send(S, R, 'msg', blob(300)); await send(R, S, 'window', blob(187))
  assert.equal(await count('mailbox'), 2)
  await database.call({ op: 'revoke-installation', body: { id: R }, admin_id: admin, aal: 'aal2' })
  assert.equal(await count('mailbox'), 0)
  assert.equal((await send(S, R, 'msg', blob(300))).status, 403)
  assert.equal((await post('list', R, {})).status, 401)
})

test('failed or slow wake never fails the send; absent wake setting is allowed', async t => {
  const failing = await setup(t, { waker: { async wake() { throw Error('SYNTHETIC_FCM_DIAGNOSTIC') } } })
  assert.equal((await failing.send(S, R, 'msg', blob(300))).status, 200)
  assert.equal(await failing.count('mailbox'), 1)
  const none = await setup(t, { waker: { wake: undefined } })
  assert.equal((await none.send(S, R, 'msg', blob(300))).status, 200)
})

test('no blob, credential or wake token in logs or error bodies', async t => {
  const { send, post } = await setup(t)
  const captured = []
  const methods = ['log', 'info', 'debug', 'warn', 'error', 'trace']
  const originals = new Map(methods.map(k => [k, console[k]]))
  try {
    for (const k of methods) console[k] = (...a) => captured.push(a.map(String).join(' '))
    const hex = blob(300)
    await send(S, R, 'msg', hex); await send(R, S, 'msg', hex); await post('fetch', R, { id: id(1) })
    await send('A'.repeat(43), R, 'msg', hex)
  } finally { for (const [k, v] of originals) console[k] = v }
  assert.deepEqual(captured, [])
})

test('direct database access is denied to client roles, and per-device budgets are isolated', async t => {
  const { db, send, post } = await setup(t)
  for (const role of ['anon', 'authenticated']) {
    await db.exec('set role ' + role)
    await assert.rejects(db.query("select public.relay_transfer('send','{}'::jsonb)"), { code: '42501' })
    await assert.rejects(db.query('select * from relay_private.sent_ids'), { code: '42501' })
    await db.exec('reset role')
  }
  const flags = (await db.query("select relrowsecurity a, relforcerowsecurity b from pg_class where oid='relay_private.sent_ids'::regclass")).rows[0]
  assert.deepEqual(flags, { a: true, b: true })
  // Sixty sends per minute per device; the sixty-first is refused, a different device is unaffected.
  for (let i = 0; i < 60; i++) assert.equal((await send(S, R, 'msg', blob(218))).status, 200)
  assert.equal((await send(S, R, 'msg', blob(218))).status, 429)
  assert.equal((await post('list', R, {})).status, 200)
  assert.equal((await send(R, S, 'window', blob(187))).status, 200)
})

test('cleanup removes old dedupe records and keeps recent ones', async t => {
  const { db, send, count } = await setup(t)
  await send(S, R, 'msg', blob(300)); await send(S, R, 'msg', blob(300))
  const target = (await db.query('select client_msg_id from relay_private.sent_ids limit 1')).rows[0].client_msg_id
  await db.query("update relay_private.sent_ids set created_at=statement_timestamp()-interval '2 hours 30 minutes' where client_msg_id=$1", [target])
  await db.query('select relay_private.cleanup()')
  assert.equal(await count('sent_ids'), 2)
  await db.query("update relay_private.sent_ids set created_at=statement_timestamp()-interval '3 hours 1 second' where client_msg_id=$1", [target])
  await db.query('select relay_private.cleanup()')
  assert.equal(await count('sent_ids'), 1)
})

test('202612090001 stale-token RPC permissions, matching, and FCM rejection classification', async t => {
  assert.equal(isPermanentFcmTokenRejection(404, { error: { status: 'NOT_FOUND', details: [{ errorCode: 'UNREGISTERED' }] } }), true)
  assert.equal(isPermanentFcmTokenRejection(404, { error: { status: 'NOT_FOUND' } }), false)
  assert.equal(isPermanentFcmTokenRejection(400, { error: { status: 'INVALID_ARGUMENT', details: [{ errorCode: 'INVALID_ARGUMENT' }] } }), false)
  assert.equal(isPermanentFcmTokenRejection(400, {
    error: {
      code: 400,
      message: 'The registration token is not a valid FCM registration token',
      status: 'INVALID_ARGUMENT',
      details: [{
        '@type': 'type.googleapis.com/google.rpc.BadRequest',
        fieldViolations: [{ field: 'message.token', description: 'Invalid registration token' }],
      }],
    },
  }), true)
  assert.equal(isPermanentFcmTokenRejection(400, {
    error: {
      code: 400,
      status: 'INVALID_ARGUMENT',
      details: [{
        '@type': 'type.googleapis.com/google.rpc.BadRequest',
        fieldViolations: [{ field: 'message.data', description: 'Payload field invalid' }],
      }],
    },
  }), false)
  assert.equal(isPermanentFcmTokenRejection(403, { error: { status: 'PERMISSION_DENIED', details: [{ errorCode: 'SENDER_ID_MISMATCH' }] } }), true)
  assert.equal(isPermanentFcmTokenRejection(403, { error: { status: 'PERMISSION_DENIED' } }), false)
  assert.equal(isPermanentFcmTokenRejection(429, { error: { status: 'RESOURCE_EXHAUSTED', details: [{ errorCode: 'QUOTA_EXCEEDED' }] } }), false)
  assert.equal(isPermanentFcmTokenRejection(500, { error: { status: 'INTERNAL' } }), false)
  assert.equal(isPermanentFcmTokenRejection(503, { error: { status: 'UNAVAILABLE' } }), false)
  assert.equal(isPermanentFcmTokenRejection(200, { name: 'projects/x/messages/1' }), false)

  // fcmErrorCodeOnly must return only status + enum code and never leak sensitive message text or token.
  assert.equal(
    fcmErrorCodeOnly(404, { error: { status: 'NOT_FOUND', message: 'SECRET_TOKEN_XYZ not found' } }),
    '404:NOT_FOUND',
  )
  assert.equal(
    fcmErrorCodeOnly(400, { error: { status: 'INVALID_ARGUMENT', message: 'bad payload SECRET_PAYLOAD' } }),
    '400:INVALID_ARGUMENT',
  )

  const h1 = await setup(t, { waker: { async wake() { return { unregister: false } } } })
  for (const role of ['anon', 'authenticated']) {
    await h1.db.exec('set role ' + role)
    await assert.rejects(h1.db.query("select public.relay_drop_push_token('wake-token-R')"), { code: '42501' })
    await h1.db.exec('reset role')
  }
  await h1.db.exec('set role service_role')
  assert.equal((await h1.db.query('select public.relay_drop_push_token($1) r', [null])).rows[0].r, false)
  assert.equal((await h1.db.query('select public.relay_drop_push_token($1) r', [''])).rows[0].r, false)
  assert.equal((await h1.db.query('select public.relay_drop_push_token($1) r', ['x'.repeat(2049)])).rows[0].r, false)
  assert.equal((await h1.db.query('select public.relay_drop_push_token($1) r', ['other-token'])).rows[0].r, false)
  await h1.db.exec('reset role')
  assert.equal((await h1.send(S, R, 'msg', blob(300))).status, 200)
  assert.equal(await h1.count('push_tokens'), 1)

  const h2 = await setup(t, { waker: { async wake() { return { unregister: true } } } })
  assert.equal((await h2.send(S, R, 'msg', blob(300))).status, 200)
  assert.equal(await h2.count('push_tokens'), 0)

  // Concurrently replaced fresh token on R must not be deleted by drop of an old token.
  const h3 = await setup(t, {
    waker: {
      async wake() {
        await h3.db.query("update relay_private.push_tokens set token='fresh-token-R' where owner_id=$1", [R])
        return { unregister: true }
      },
    },
  })
  assert.equal((await h3.send(S, R, 'msg', blob(300))).status, 200)
  assert.deepEqual((await h3.db.query('select token from relay_private.push_tokens where owner_id=$1', [R])).rows, [{ token: 'fresh-token-R' }])

  // Failing dropPushToken must never fail send or leak error details.
  const broken = createHandler({
    database: {
      ...h3.database,
      async dropPushToken() { throw Error('SYNTHETIC_DROP_FAILURE') },
    },
    waker: { async wake() { return { unregister: true } } },
    adminOrigin: 'https://panel.invalid',
    verifyAdmin: async () => { throw Error('no admin') },
  })
  const loggedCodes = []
  const warnLines = []
  const origWarn = console.warn
  console.warn = (...a) => warnLines.push(a.map(String).join(' '))
  try {
    const kept = createHandler({
      database: h1.database,
      onFcmKeptError(code) { loggedCodes.push(code) },
      waker: {
        async wake() {
          return {
            unregister: false,
            errorCode: fcmErrorCodeOnly(400, {
              error: {
                status: 'INVALID_ARGUMENT',
                message: 'SECRET_PAYLOAD_SHOULD_NOT_APPEAR',
                details: [{ '@type': 'type.googleapis.com/google.rpc.BadRequest', fieldViolations: [{ field: 'message.data' }] }],
              },
            }),
          }
        },
      },
      adminOrigin: 'https://panel.invalid',
      verifyAdmin: async () => { throw Error('no admin') },
    })
    const keptRes = await kept(new Request('https://local.invalid/v2/mailbox/send', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + bearer(S) },
      body: JSON.stringify({ to: R, kind: 'msg', client_msg_id: cmid(), blob: blob(300) }),
    }))
    assert.equal(keptRes.status, 200)
    assert.equal(await h1.count('push_tokens'), 1)
    assert.deepEqual(kept.fcmKeptErrorCounts(), { total: 1, byCode: { '400:INVALID_ARGUMENT': 1 } })
    assert.deepEqual(loggedCodes, ['400:INVALID_ARGUMENT'])
    assert.deepEqual(warnLines, ['fcm_wake_error 400:INVALID_ARGUMENT'])

    // Bare 404 NOT_FOUND keeps token, counts, and emits error code only.
    const bare404 = createHandler({
      database: h1.database,
      waker: {
        async wake() {
          return { unregister: false, errorCode: fcmErrorCodeOnly(404, { error: { status: 'NOT_FOUND', message: 'SECRET_TOKEN_404' } }) }
        },
      },
      adminOrigin: 'https://panel.invalid',
      verifyAdmin: async () => { throw Error('no admin') },
    })
    assert.equal((await bare404(new Request('https://local.invalid/v2/mailbox/send', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + bearer(S) },
      body: JSON.stringify({ to: R, kind: 'msg', client_msg_id: cmid(), blob: blob(300) }),
    }))).status, 200)
    assert.equal(await h1.count('push_tokens'), 1)
    assert.deepEqual(bare404.fcmKeptErrorCounts(), { total: 1, byCode: { '404:NOT_FOUND': 1 } })
    assert.deepEqual(warnLines, ['fcm_wake_error 400:INVALID_ARGUMENT', 'fcm_wake_error 404:NOT_FOUND'])
  } finally {
    console.warn = origWarn
  }

  const res = await broken(new Request('https://local.invalid/v2/mailbox/send', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + bearer(S) },
    body: JSON.stringify({ to: R, kind: 'msg', client_msg_id: cmid(), blob: blob(300) }),
  }))
  assert.equal(res.status, 200)
  assert.deepEqual(await res.json(), { ok: true })
})
