#!/usr/bin/env node
/**
 * Hosted staging verification harness (H2 + H3) for Relay SMS v2.
 *
 * Usage:
 *   node tools/hosted_verify.mjs --ref <staging-project-ref> [--skip-fcm]
 *
 * Optionally reads SUPABASE_CLI (defaults to 'supabase' on PATH), ADMIN_ORIGIN,
 * SUPABASE_ANON_KEY, SUPABASE_SERVICE_ROLE_KEY, SUPABASE_PUBLISHABLE_KEY.
 * Refuses to run unless --ref matches an entry in tools/staging-allowlist.json.
 * Uses only synthetic identities and cleans up created DB rows and auth users.
 */
import assert from 'node:assert/strict'
import { createHash, createHmac, randomBytes } from 'node:crypto'
import { execFileSync } from 'node:child_process'
import { readFile } from 'node:fs/promises'

const ADMIN_ORIGIN = process.env.ADMIN_ORIGIN || 'https://admin.relaysms.invalid'

function parseArgs(argv) {
  const out = { ref: null, skipFcm: false }
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i]
    if (a === '--ref') out.ref = argv[++i] ?? null
    else if (a === '--skip-fcm') out.skipFcm = true
    else throw Error(`Unknown argument: ${a}`)
  }
  return out
}

const sha256Hex = (buf) => createHash('sha256').update(buf).digest('hex')
const randHex = (bytes) => randomBytes(bytes).toString('hex')
const blobHex = (n, fill = 0xab) => '02' + Buffer.alloc(n - 1, fill).toString('hex')

function generateTotp(base32Secret, stepSeconds = 30, digits = 6) {
  const alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567'
  const clean = base32Secret.replace(/=+$/g, '').toUpperCase()
  let bits = 0
  let value = 0
  const bytes = []
  for (const ch of clean) {
    const idx = alphabet.indexOf(ch)
    if (idx === -1) continue
    value = (value << 5) | idx
    bits += 5
    if (bits >= 8) {
      bytes.push((value >>> (bits - 8)) & 0xff)
      bits -= 8
    }
  }
  const key = Buffer.from(bytes)
  const counter = BigInt(Math.floor(Date.now() / 1000 / stepSeconds))
  const msg = Buffer.alloc(8)
  msg.writeBigUInt64BE(counter)
  const digest = createHmac('sha1', key).update(msg).digest()
  const offset = digest[digest.length - 1] & 0x0f
  const code =
    ((digest[offset] & 0x7f) << 24) |
    ((digest[offset + 1] & 0xff) << 16) |
    ((digest[offset + 2] & 0xff) << 8) |
    (digest[offset + 3] & 0xff)
  return String(code % 10 ** digits).padStart(digits, '0')
}

function makeSupabaseRunner(supabaseCli, ref) {
  function fetchApiKeys() {
    const out = execFileSync(
      supabaseCli,
      ['projects', 'api-keys', `--remote=${ref}`, '--reveal', '-o', 'json'],
      { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 2 * 1024 * 1024 },
    )
    const keys = JSON.parse(out)
    return {
      publishable: keys.find((k) => k.type === 'publishable')?.api_key || null,
      secret: keys.find((k) => k.type === 'secret')?.api_key || null,
      legacyAnon: keys.find((k) => k.name === 'anon' && k.type === 'legacy')?.api_key || null,
      legacyServiceRole: keys.find((k) => k.name === 'service_role' && k.type === 'legacy')?.api_key || null,
    }
  }

  function runSql(sql, { readOnly = false } = {}) {
    const args = ['db', 'query', `--remote=${ref}`, '-o', 'json']
    args.push(readOnly ? '--read-only' : '--yes')
    args.push(sql)
    const out = execFileSync(supabaseCli, args, {
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'pipe'],
      maxBuffer: 4 * 1024 * 1024,
    })
    const parsed = JSON.parse(out)
    return parsed.rows ?? []
  }

  return { fetchApiKeys, runSql }
}

async function httpJson(url, { method = 'POST', headers = {}, body } = {}) {
  const res = await fetch(url, {
    method,
    headers,
    body: body === undefined ? undefined : typeof body === 'string' ? body : JSON.stringify(body),
  })
  const text = await res.text()
  let json = null
  try {
    json = text ? JSON.parse(text) : null
  } catch {
    json = null
  }
  return { status: res.status, headers: res.headers, text, json }
}

function assertNoSecretLeak(text, secrets) {
  for (const s of secrets) {
    if (s && s.length >= 8 && text.includes(s)) {
      throw Error('Secret material leaked in response or log output!')
    }
  }
}

async function main() {
  const args = parseArgs(process.argv.slice(2))
  const allowlist = JSON.parse(
    await readFile(new URL('./staging-allowlist.json', import.meta.url), 'utf8'),
  )
  assert(
    Array.isArray(allowlist.allowedStagingRefs),
    'tools/staging-allowlist.json missing allowedStagingRefs array',
  )
  if (!args.ref || !/^[a-z0-9]{20}$/.test(args.ref)) {
    throw Error('Refusing to run: pass --ref <20-char staging ref>')
  }
  if (!allowlist.allowedStagingRefs.includes(args.ref)) {
    throw Error(`Refusing to run: target ref "${args.ref}" is not in tools/staging-allowlist.json`)
  }

  const supabaseCli = process.env.SUPABASE_CLI || 'supabase'
  const { fetchApiKeys, runSql } = makeSupabaseRunner(supabaseCli, args.ref)

  let publishableKey = process.env.SUPABASE_PUBLISHABLE_KEY || null
  let secretKey = process.env.SUPABASE_SECRET_KEY || null
  let legacyAnonKey = null
  let legacyServiceRoleKey = null
  if (!publishableKey || !secretKey) {
    const fetched = fetchApiKeys()
    publishableKey = publishableKey || fetched.publishable
    secretKey = secretKey || fetched.secret
    legacyAnonKey = fetched.legacyAnon
    legacyServiceRoleKey = fetched.legacyServiceRole
  }
  if (!publishableKey || !secretKey) {
    throw Error('Could not obtain new publishable and secret keys from env or supabase CLI (--reveal)')
  }

  const baseUrl = `https://${args.ref}.supabase.co`
  const relayUrl = `${baseUrl}/functions/v1/relay`
  const secretsToGuard = [publishableKey, secretKey, legacyAnonKey, legacyServiceRoleKey].filter(Boolean)

  const createdDeviceIds = []
  const createdAuthUserIds = []
  const createdAdminUuids = []
  const createdInviteHashes = []

  const results = { passed: 0, failed: 0, skipped: 0, checks: [] }
  async function check(name, fn) {
    try {
      const detail = await fn()
      results.passed++
      results.checks.push({ name, status: 'PASS', detail: detail || '' })
      console.log(`[PASS] ${name}${detail ? ` — ${detail}` : ''}`)
    } catch (err) {
      results.failed++
      const msg = err?.message || String(err)
      results.checks.push({ name, status: 'FAIL', detail: msg })
      console.error(`[FAIL] ${name} — ${msg}`)
      throw err
    }
  }

  const postRelay = async (path, bearer, body, extraHeaders = {}) => {
    const headers = { 'Content-Type': 'application/json', ...extraHeaders }
    if (bearer) headers.Authorization = `Bearer ${bearer}`
    const r = await httpJson(`${relayUrl}${path}`, { method: 'POST', headers, body })
    assertNoSecretLeak(r.text, secretsToGuard)
    return r
  }

  const postAdmin = (path, adminJwt, body) =>
    postRelay(path, adminJwt, body, { Origin: ADMIN_ORIGIN })

  async function enrollDevice(adminJwt, role, label) {
    const inv = await postAdmin('/v2/admin/create-invite', adminJwt, { role, label, ttl_minutes: 5 })
    assert.equal(inv.status, 200, `create-invite failed: ${inv.status}`)
    const inviteRaw = inv.json.invite
    createdInviteHashes.push(sha256Hex(Buffer.from(inviteRaw, 'hex')))
    const secret = randomBytes(32)
    const bearer = secret.toString('base64url')
    secretsToGuard.push(bearer, secret.toString('hex'))
    const credHash = sha256Hex(secret)
    const enr = await postRelay('/v2/enroll', null, { invite: inviteRaw, credential_hash: credHash })
    assert.equal(enr.status, 200, `enroll failed: ${enr.status}`)
    const devId = enr.json.id
    createdDeviceIds.push(devId)
    const reuse = await postRelay('/v2/enroll', null, { invite: inviteRaw, credential_hash: credHash })
    assert.equal(reuse.status, 403, 'invite reuse should fail with 403')
    return { id: devId, bearer }
  }

  async function pairRoute(adminJwt, sender, receiver, nonceByte) {
    const nonceHash = Buffer.alloc(32, nonceByte).toString('hex')
    const sFp = sha256Hex(Buffer.from('fp-s-' + sender.id)).slice(0, 32)
    const rFp = sha256Hex(Buffer.from('fp-r-' + receiver.id)).slice(0, 32)
    assert.equal(
      (await postRelay('/v2/pair/confirm', sender.bearer, {
        peer_id: receiver.id, nonce_hash: nonceHash, self_fp: sFp, peer_fp: rFp,
      })).status,
      200,
    )
    assert.equal(
      (await postRelay('/v2/pair/confirm', receiver.bearer, {
        peer_id: sender.id, nonce_hash: nonceHash, self_fp: rFp, peer_fp: sFp,
      })).status,
      200,
    )
    assert.equal(
      (await postAdmin('/v2/admin/approve-route', adminJwt, {
        sender: sender.id, receiver: receiver.id, nonce_hash: nonceHash, sender_fp: sFp, receiver_fp: rFp,
      })).status,
      200,
    )
  }

  async function createSyntheticUser(email, password) {
    const res = await httpJson(`${baseUrl}/auth/v1/admin/users`, {
      method: 'POST',
      headers: {
        apikey: secretKey,
        'Content-Type': 'application/json',
      },
      body: { email, password, email_confirm: true },
    })
    assert.equal(res.status, 200, `createSyntheticUser failed: ${res.status} ${res.text}`)
    const uid = res.json.id
    createdAuthUserIds.push(uid)
    return uid
  }

  async function signInAndTotp(email, password) {
    const login = await httpJson(`${baseUrl}/auth/v1/token?grant_type=password`, {
      method: 'POST',
      headers: { apikey: publishableKey, 'Content-Type': 'application/json' },
      body: { email, password },
    })
    assert.equal(login.status, 200, `password sign-in failed: ${login.status}`)
    const aal1Jwt = login.json.access_token
    secretsToGuard.push(aal1Jwt)

    const enroll = await httpJson(`${baseUrl}/auth/v1/factors`, {
      method: 'POST',
      headers: {
        apikey: publishableKey,
        Authorization: `Bearer ${aal1Jwt}`,
        'Content-Type': 'application/json',
      },
      body: { factor_type: 'totp', friendly_name: 'verify-' + randHex(4) },
    })
    assert.equal(enroll.status, 200, `totp enroll failed: ${enroll.status} ${enroll.text}`)
    const factorId = enroll.json.id
    const totpSecret = enroll.json.totp.secret
    secretsToGuard.push(totpSecret)

    const chal = await httpJson(`${baseUrl}/auth/v1/factors/${factorId}/challenge`, {
      method: 'POST',
      headers: {
        apikey: publishableKey,
        Authorization: `Bearer ${aal1Jwt}`,
        'Content-Type': 'application/json',
      },
      body: {},
    })
    assert.equal(chal.status, 200, `totp challenge failed: ${chal.status}`)
    const code = generateTotp(totpSecret)
    const ver = await httpJson(`${baseUrl}/auth/v1/factors/${factorId}/verify`, {
      method: 'POST',
      headers: {
        apikey: publishableKey,
        Authorization: `Bearer ${aal1Jwt}`,
        'Content-Type': 'application/json',
      },
      body: { challenge_id: chal.json.id, code },
    })
    assert.equal(ver.status, 200, `totp verify failed: ${ver.status} ${ver.text}`)
    const aal2Jwt = ver.json.access_token
    secretsToGuard.push(aal2Jwt)
    return { aal1Jwt, aal2Jwt }
  }

  let adminJwt = null
  let adminUid = null
  let s1, s2, s3, s4, r1

  try {
    console.log(`Target ref: ${args.ref} (verified against tools/staging-allowlist.json)`)

    await check('H3 hosted Deno Edge /health and CORS preflight', async () => {
      const h = await httpJson(`${relayUrl}/health`, { method: 'GET' })
      assert.equal(h.status, 200)
      assert.deepEqual(h.json, { ok: true })
      assert.equal(h.headers.get('cache-control'), 'no-store')
      const opt = await fetch(`${relayUrl}/v2/admin/registry`, {
        method: 'OPTIONS',
        headers: { Origin: ADMIN_ORIGIN },
      })
      assert.equal(opt.status, 204)
      assert.equal(opt.headers.get('access-control-allow-origin'), ADMIN_ORIGIN)
      return `served-by=${h.headers.get('x-served-by') || 'edge'}`
    })

    await check('H3 pg_cron relay-v2-private-cleanup scheduled & running', async () => {
      const jobs = runSql(
        "select jobid, schedule, command, active from cron.job where jobname='relay-v2-private-cleanup';",
        { readOnly: true },
      )
      assert.equal(jobs.length, 1, `Expected 1 cron job, got ${jobs.length}`)
      assert.equal(jobs[0].schedule, '* * * * *')
      assert.equal(jobs[0].command, 'select relay_private.cleanup()')
      assert.equal(jobs[0].active, true)
      const runs = runSql(
        "select count(*)::int as n from cron.job_run_details d join cron.job j using(jobid) where j.jobname='relay-v2-private-cleanup' and d.status='succeeded';",
        { readOnly: true },
      )
      assert(Number(runs[0].n) >= 1, `Expected >=1 succeeded cron run, got ${runs[0].n}`)
      return `runs=${runs[0].n}`
    })

    await check('H2 PostgREST new publishable key denied & disabled legacy keys rejected (RLS forced)', async () => {
      if (legacyAnonKey) {
        const leg = await httpJson(`${baseUrl}/rest/v1/`, { method: 'GET', headers: { apikey: legacyAnonKey } })
        assert.equal(leg.status, 401, `Expected legacy anon key disabled (401), got ${leg.status}`)
      }
      if (legacyServiceRoleKey) {
        const legSvc = await httpJson(`${baseUrl}/auth/v1/admin/users?page=1&per_page=1`, {
          method: 'GET',
          headers: { apikey: legacyServiceRoleKey, Authorization: `Bearer ${legacyServiceRoleKey}` },
        })
        assert.equal(legSvc.status, 401, `Expected legacy service_role key disabled (401), got ${legSvc.status}`)
      }

      const root = await httpJson(`${baseUrl}/rest/v1/`, {
        method: 'GET',
        headers: { apikey: publishableKey },
      })
      for (const tbl of ['installations', 'mailbox', 'routes', 'admins', 'budgets', 'push_tokens', 'sent_ids', 'relay_private']) {
        assert(!root.text.includes(`"/${tbl}"`), `Table ${tbl} exposed on PostgREST!`)
      }
      for (const tbl of ['installations', 'mailbox', 'routes', 'admins', 'budgets', 'push_tokens', 'controls', 'audit', 'invites', 'confirmations', 'sent_ids']) {
        const res = await httpJson(`${baseUrl}/rest/v1/${tbl}?select=*`, {
          method: 'GET',
          headers: {
            apikey: publishableKey,
            'Accept-Profile': 'relay_private',
          },
        })
        assert([401, 403, 404, 406].includes(res.status), `Unexpected status ${res.status} on ${tbl}`)
      }
      for (const [fn, payload] of [
        ['relay_access_control', { op: 'registry', body: {} }],
        ['relay_transfer', { op: 'fetch', body: {} }],
        ['relay_drop_push_token', { stale_token: 'dummy' }],
      ]) {
        const res = await httpJson(`${baseUrl}/rest/v1/rpc/${fn}`, {
          method: 'POST',
          headers: {
            apikey: publishableKey,
            'Content-Type': 'application/json',
          },
          body: payload,
        })
        assert([401, 403, 404].includes(res.status), `Unexpected RPC status ${res.status} on ${fn}`)
      }
      const rlsRows = runSql(
        "select bool_and(relrowsecurity and relforcerowsecurity) as all_forced from pg_class where relnamespace='relay_private'::regnamespace and relkind='r';",
        { readOnly: true },
      )
      assert.equal(rlsRows[0].all_forced, true, 'Not all relay_private tables have forced RLS')
      return 'legacy keys rejected 401; publishable key denied on 11 tables + 3 RPCs; all relay_private tables force RLS'
    })

    await check('H3 GoTrue admin JWT verification (aal1 rejected, non-allowlisted rejected, aal2+allowlisted accepted)', async () => {
      const pw = `Relay-${randHex(12)}!`
      const email1 = `staging-admin-${randHex(6)}@example.invalid`
      const email2 = `staging-outsider-${randHex(6)}@example.invalid`
      adminUid = await createSyntheticUser(email1, pw)
      await createSyntheticUser(email2, pw)

      const u1 = await signInAndTotp(email1, pw)
      const u2 = await signInAndTotp(email2, pw)

      // aal2 NOT in allowlist -> 403
      assert.equal((await postAdmin('/v2/admin/registry', u2.aal2Jwt, {})).status, 403)
      // insert ONLY adminUid into relay_private.admins
      runSql(`insert into relay_private.admins values ('${adminUid}');`)
      createdAdminUuids.push(adminUid)
      // aal1 IN allowlist -> 403
      assert.equal((await postAdmin('/v2/admin/registry', u1.aal1Jwt, {})).status, 403)
      // Wrong Origin -> 403
      assert.equal(
        (await postRelay('/v2/admin/registry', u1.aal2Jwt, {}, { Origin: 'https://evil.invalid' })).status,
        403,
      )
      // Bad JWT -> 401
      assert.equal((await postAdmin('/v2/admin/registry', u1.aal2Jwt.slice(0, -4) + 'AAAA', {})).status, 401)
      // aal2 + allowlist + exact Origin -> 200
      const ok = await postAdmin('/v2/admin/registry', u1.aal2Jwt, {})
      assert.equal(ok.status, 200)
      adminJwt = u1.aal2Jwt
      return 'aal2+allowlist accepted; aal1/outsider/bad-origin rejected'
    })

    await check('H2 enroll synthetic devices (S1..S4, R1) and bilateral pairing approval', async () => {
      s1 = await enrollDevice(adminJwt, 'sender', 'verify-s1')
      s2 = await enrollDevice(adminJwt, 'sender', 'verify-s2')
      s3 = await enrollDevice(adminJwt, 'sender', 'verify-s3')
      s4 = await enrollDevice(adminJwt, 'sender', 'verify-s4')
      r1 = await enrollDevice(adminJwt, 'receiver', 'verify-r1')

      const nh = 'ab'.repeat(32), fpA = '11'.repeat(16), fpB = '22'.repeat(16)
      assert.equal((await postRelay('/v2/pair/confirm', s1.bearer, { peer_id: r1.id, nonce_hash: nh, self_fp: fpA, peer_fp: fpB })).status, 200)
      assert.equal((await postRelay('/v2/pair/confirm', r1.bearer, { peer_id: s1.id, nonce_hash: nh, self_fp: fpB, peer_fp: fpB })).status, 200)
      assert.equal((await postAdmin('/v2/admin/approve-route', adminJwt, { sender: s1.id, receiver: r1.id, nonce_hash: nh, sender_fp: fpA, receiver_fp: fpB })).status, 403)
      assert.equal((await postAdmin('/v2/admin/unpair', adminJwt, { sender: s1.id, receiver: r1.id })).status, 200)

      await pairRoute(adminJwt, s1, r1, 0x11)
      await pairRoute(adminJwt, s2, r1, 0x22)
      await pairRoute(adminJwt, s3, r1, 0x33)
      await pairRoute(adminJwt, s4, r1, 0x44)
      for (const dev of [s1, r1]) {
        const l = await postRelay('/v2/mailbox/list', dev.bearer, {})
        const ids = l.json.control.map((c) => c.id)
        if (ids.length) await postRelay('/v2/mailbox/control-ack', dev.bearer, { ids })
      }
      return '5 devices enrolled, mismatch rejected 403, 4 routes approved'
    })

    await check('H2 direction rules, send/list/fetch/ack (window, ack, msg), idempotency, control-ack', async () => {
      assert.equal((await postRelay('/v2/mailbox/send', r1.bearer, { to: s1.id, kind: 'msg', client_msg_id: randHex(16), blob: blobHex(300) })).status, 403)
      assert.equal((await postRelay('/v2/mailbox/send', s1.bearer, { to: r1.id, kind: 'window', client_msg_id: randHex(16), blob: blobHex(187) })).status, 403)
      assert.equal((await postRelay('/v2/mailbox/send', r1.bearer, { to: s1.id, kind: 'ack', client_msg_id: randHex(16), blob: blobHex(187) })).status, 403)
      assert.equal((await postRelay('/v2/mailbox/send', s1.bearer, { to: randHex(16), kind: 'msg', client_msg_id: randHex(16), blob: blobHex(300) })).status, 403)

      const winBlob = blobHex(187, 0x31)
      const ackBlob = blobHex(187, 0x41)
      const msgBlob = blobHex(300, 0x51)
      const msgCmid = randHex(16)

      assert.equal((await postRelay('/v2/mailbox/send', r1.bearer, { to: s1.id, kind: 'window', client_msg_id: randHex(16), blob: winBlob })).status, 200)
      assert.equal((await postRelay('/v2/mailbox/send', s1.bearer, { to: r1.id, kind: 'ack', client_msg_id: randHex(16), blob: ackBlob })).status, 200)
      assert.equal((await postRelay('/v2/mailbox/send', s1.bearer, { to: r1.id, kind: 'msg', client_msg_id: msgCmid, blob: msgBlob })).status, 200)
      assert.equal((await postRelay('/v2/mailbox/send', s1.bearer, { to: r1.id, kind: 'msg', client_msg_id: msgCmid, blob: msgBlob })).status, 200)

      const sList = await postRelay('/v2/mailbox/list', s1.bearer, {})
      assert.equal(sList.status, 200)
      assert.equal(sList.json.blobs.length, 1)
      assert.equal(sList.json.blobs[0].kind, 'window')
      const wFetch = await postRelay('/v2/mailbox/fetch', s1.bearer, { id: sList.json.blobs[0].id })
      assert.equal(wFetch.status, 200)
      assert.equal(wFetch.json.blob, winBlob)
      assert.equal((await postRelay('/v2/mailbox/ack', s1.bearer, { id: sList.json.blobs[0].id })).status, 200)

      const rList = await postRelay('/v2/mailbox/list', r1.bearer, {})
      assert.equal(rList.status, 200)
      assert.equal(rList.text.includes(msgBlob), false)
      assert.deepEqual(rList.json.blobs.map((b) => b.kind).sort(), ['ack', 'msg'])
      for (const b of rList.json.blobs) {
        const f = await postRelay('/v2/mailbox/fetch', r1.bearer, { id: b.id })
        assert.equal(f.status, 200)
        assert.equal(f.json.blob, b.kind === 'ack' ? ackBlob : msgBlob)
        assert.equal((await postRelay('/v2/mailbox/ack', r1.bearer, { id: b.id })).status, 200)
      }
      assert.equal((await postRelay('/v2/mailbox/send', s1.bearer, { to: r1.id, kind: 'msg', client_msg_id: msgCmid, blob: msgBlob })).status, 200)
      assert.equal((await postRelay('/v2/mailbox/list', r1.bearer, {})).json.blobs.length, 0)

      assert.equal((await postAdmin('/v2/admin/close-window', adminJwt, { sender: s1.id, receiver: r1.id })).status, 200)
      for (const dev of [s1, r1]) {
        const cl = (await postRelay('/v2/mailbox/list', dev.bearer, {})).json.control
        assert.equal(cl.length, 1)
        assert.equal(cl[0].type, 'close')
        assert.equal((await postRelay('/v2/mailbox/control-ack', dev.bearer, { ids: [cl[0].id] })).status, 200)
        assert.equal((await postRelay('/v2/mailbox/list', dev.bearer, {})).json.control.length, 0)
      }
      return 'window/ack/msg round trip, idempotency & control-ack verified'
    })

    await check('H2 per-kind TTL boundaries (msg 15m, window/ack 30m)', async () => {
      assert.equal((await postRelay('/v2/mailbox/send', s1.bearer, { to: r1.id, kind: 'msg', client_msg_id: randHex(16), blob: blobHex(218, 0x61) })).status, 200)
      assert.equal((await postRelay('/v2/mailbox/send', s1.bearer, { to: r1.id, kind: 'ack', client_msg_id: randHex(16), blob: blobHex(187, 0x62) })).status, 200)
      assert.equal((await postRelay('/v2/mailbox/send', r1.bearer, { to: s1.id, kind: 'window', client_msg_id: randHex(16), blob: blobHex(187, 0x63) })).status, 200)

      const rItems = (await postRelay('/v2/mailbox/list', r1.bearer, {})).json.blobs
      const sItems = (await postRelay('/v2/mailbox/list', s1.bearer, {})).json.blobs
      const msgId = rItems.find((b) => b.kind === 'msg').id
      const ackId = rItems.find((b) => b.kind === 'ack').id
      const winId = sItems.find((b) => b.kind === 'window').id

      runSql(`
        update relay_private.mailbox set created_at = statement_timestamp() - interval '885 seconds' where id = '${msgId}';
        update relay_private.mailbox set created_at = statement_timestamp() - interval '1785 seconds' where id in ('${ackId}','${winId}');
      `)
      assert.equal((await postRelay('/v2/mailbox/fetch', r1.bearer, { id: msgId })).status, 200)
      assert.equal((await postRelay('/v2/mailbox/fetch', r1.bearer, { id: ackId })).status, 200)
      assert.equal((await postRelay('/v2/mailbox/fetch', s1.bearer, { id: winId })).status, 200)

      runSql(`
        update relay_private.mailbox set created_at = statement_timestamp() - interval '901 seconds' where id = '${msgId}';
        update relay_private.mailbox set created_at = statement_timestamp() - interval '901 seconds' where id in ('${ackId}','${winId}');
      `)
      assert.equal((await postRelay('/v2/mailbox/fetch', r1.bearer, { id: msgId })).status, 404)
      assert.equal((await postRelay('/v2/mailbox/fetch', r1.bearer, { id: ackId })).status, 200)
      assert.equal((await postRelay('/v2/mailbox/fetch', s1.bearer, { id: winId })).status, 200)

      runSql(`
        update relay_private.mailbox set created_at = statement_timestamp() - interval '1802 seconds' where id in ('${ackId}','${winId}');
      `)
      assert.equal((await postRelay('/v2/mailbox/fetch', r1.bearer, { id: ackId })).status, 404)
      assert.equal((await postRelay('/v2/mailbox/fetch', s1.bearer, { id: winId })).status, 404)
      assert.equal((await postRelay('/v2/mailbox/list', r1.bearer, {})).json.blobs.length, 0)
      assert.equal((await postRelay('/v2/mailbox/list', s1.bearer, {})).json.blobs.length, 0)
      runSql(`delete from relay_private.mailbox where id in ('${msgId}','${ackId}','${winId}');`)
      return 'msg=900s (expires while window/ack stay alive), window=1800s, ack=1800s verified live via fetch/list'
    })

    await check('H2 queue cap 200 through hosted API (4x50=200 ok, 201st 429, ack frees slot)', async () => {
      for (let i = 0; i < 50; i++) {
        const resList = await Promise.all(
          [s1, s2, s3, s4].map((snd) =>
            postRelay('/v2/mailbox/send', snd.bearer, {
              to: r1.id, kind: 'msg', client_msg_id: randHex(16), blob: blobHex(218, 0x70),
            }),
          ),
        )
        for (const r of resList) {
          assert.equal(r.status, 200, `cap prefill round ${i} failed: ${r.status}`)
        }
      }
      const overflowCmid = randHex(16)
      const overflow = await postRelay('/v2/mailbox/send', s4.bearer, {
        to: r1.id, kind: 'msg', client_msg_id: overflowCmid, blob: blobHex(218, 0x71),
      })
      assert.equal(overflow.status, 429, `Expected 429 on 201st row, got ${overflow.status}`)

      const one = (await postRelay('/v2/mailbox/list', r1.bearer, {})).json.blobs[0].id
      assert.equal((await postRelay('/v2/mailbox/ack', r1.bearer, { id: one })).status, 200)
      const retry = await postRelay('/v2/mailbox/send', s4.bearer, {
        to: r1.id, kind: 'msg', client_msg_id: overflowCmid, blob: blobHex(218, 0x71),
      })
      assert.equal(retry.status, 200, 'Retry after ack should succeed (429 left no sent_id)')
      runSql(`delete from relay_private.mailbox where dst = '${r1.id}';`)
      return '200 passed, 201st=429, post-ack retry=200'
    })

    await check('H2 revocation clears sender credentials/queued blobs and delivers peer_revoked control', async () => {
      assert.equal((await postRelay('/v2/mailbox/send', s2.bearer, { to: r1.id, kind: 'msg', client_msg_id: randHex(16), blob: blobHex(250, 0x80) })).status, 200)
      assert.equal((await postAdmin('/v2/admin/revoke-installation', adminJwt, { id: s2.id })).status, 200)
      assert.equal((await postRelay('/v2/mailbox/list', s2.bearer, {})).status, 401)
      assert.equal((await postRelay('/v2/mailbox/send', s2.bearer, { to: r1.id, kind: 'msg', client_msg_id: randHex(16), blob: blobHex(250, 0x81) })).status, 401)
      const rAfter = await postRelay('/v2/mailbox/list', r1.bearer, {})
      assert.equal(rAfter.status, 200)
      assert.equal(rAfter.json.blobs.length, 0)
      assert(rAfter.json.control.some((c) => c.type === 'peer_revoked' && c.peer === s2.id))
      await postRelay('/v2/mailbox/control-ack', r1.bearer, { ids: rAfter.json.control.map((c) => c.id) })
      return 'sender 401, blob purged, peer_revoked delivered'
    })

    await check('H2 budget exhaustion (device=60->429, admin=60->429, anon authfail=120->429)', async () => {
      const waitWindow = async () => {
        while (new Date().getUTCSeconds() >= 42) {
          await new Promise((r) => setTimeout(r, 1000))
        }
      }
      const runBatched = async (total, batchSize, fn) => {
        const statuses = []
        for (let off = 0; off < total; off += batchSize) {
          const n = Math.min(batchSize, total - off)
          const res = await Promise.all(Array.from({ length: n }, (_, k) => fn(off + k)))
          statuses.push(...res.map((r) => r.status))
        }
        return statuses
      }

      const sBud = await enrollDevice(adminJwt, 'sender', 'verify-budget')
      await pairRoute(adminJwt, sBud, r1, 0x55)

      await waitWindow()
      const devStatuses = await runBatched(60, 10, () =>
        postRelay('/v2/mailbox/send', sBud.bearer, {
          to: r1.id, kind: 'msg', client_msg_id: randHex(16), blob: blobHex(218, 0x90),
        }),
      )
      assert.equal(devStatuses.filter((s) => s === 200).length, 60, `device statuses: ${devStatuses}`)
      assert.equal(
        (await postRelay('/v2/mailbox/send', sBud.bearer, {
          to: r1.id, kind: 'msg', client_msg_id: randHex(16), blob: blobHex(218, 0x90),
        })).status,
        429,
      )
      runSql(`delete from relay_private.mailbox where dst = '${r1.id}';`)

      await waitWindow()
      runSql(`delete from relay_private.budgets where scope like 'admin:${adminUid}%';`)
      const admStatuses = await runBatched(60, 10, () => postAdmin('/v2/admin/registry', adminJwt, {}))
      assert.equal(admStatuses.filter((s) => s === 200).length, 60, `admin statuses: ${admStatuses}`)
      assert.equal((await postAdmin('/v2/admin/registry', adminJwt, {})).status, 429)
      assert.equal((await postAdmin('/v2/admin/close-window', adminJwt, { sender: sBud.id, receiver: r1.id })).status, 200)

      await waitWindow()
      runSql(`delete from relay_private.budgets where scope like 'authfail:%';`)
      const junkBearer = Buffer.alloc(32, 0xee).toString('base64url')
      const authStatuses = await runBatched(120, 10, () =>
        postRelay('/v2/mailbox/control-ack', junkBearer, { ids: [] }),
      )
      assert.equal(authStatuses.filter((s) => s === 401).length, 120, `authfail statuses: ${authStatuses}`)
      assert.equal((await postRelay('/v2/mailbox/control-ack', junkBearer, { ids: [] })).status, 429)
      assert.equal((await postRelay('/v2/mailbox/control-ack', r1.bearer, { ids: [] })).status, 200)
      return 'device 60->429, admin 60->429 (emergency close 200), authfail 120->429 (valid device 200)'
    })

    if (args.skipFcm) {
      results.skipped++
      results.checks.push({ name: 'H3 FCM waker invalid-token handling', status: 'NOT VERIFIED', detail: '--skip-fcm set (pending FCM secrets)' })
      console.log('[NOT VERIFIED] H3 FCM waker invalid-token handling (--skip-fcm; pending Firebase SA secrets)')
    } else {
      await check('H3 FCM waker reaches Google with dummy token and unregisters stale token cleanly', async () => {
        const dummyToken = 'dummy-invalid-fcm-token-' + randHex(8)
        assert.equal((await postRelay('/v2/push-token', r1.bearer, { token: dummyToken })).status, 200)
        const before = runSql(
          `select count(*)::int as n from relay_private.push_tokens where owner_id = '${r1.id}' and token = '${dummyToken}';`,
          { readOnly: true },
        )
        assert.equal(before[0].n, 1, 'Expected dummy token persisted before wake')
        const sendRes = await postRelay('/v2/mailbox/send', s1.bearer, {
          to: r1.id, kind: 'msg', client_msg_id: randHex(16), blob: blobHex(218, 0x99),
        })
        assert.equal(sendRes.status, 200)
        assert.deepEqual(sendRes.json, { ok: true })
        const after = runSql(
          `select count(*)::int as n from relay_private.push_tokens where owner_id = '${r1.id}' and token = '${dummyToken}';`,
          { readOnly: true },
        )
        assert.equal(after[0].n, 0, 'Expected permanently rejected dummy FCM token to be deleted from relay_private.push_tokens')
        return 'send returned 200 cleanly; Google rejected dummy token and push_tokens row dropped (1 -> 0)'
      })
    }

    console.log(`\nSUMMARY: passed=${results.passed}, failed=${results.failed}, not_verified=${results.skipped}`)
  } finally {
    try {
      const statements = []
      if (createdDeviceIds.length > 0) {
        const idList = createdDeviceIds.map((x) => `'${x}'`).join(',')
        statements.push(
          `delete from relay_private.mailbox where src in (${idList}) or dst in (${idList});`,
          `delete from relay_private.sent_ids where src in (${idList});`,
          `delete from relay_private.controls where owner_id in (${idList}) or peer in (${idList});`,
          `delete from relay_private.push_tokens where owner_id in (${idList});`,
          `delete from relay_private.confirmations where owner_id in (${idList}) or peer in (${idList});`,
          `delete from relay_private.routes where sender in (${idList}) or receiver in (${idList});`,
          `delete from relay_private.audit where target in (${idList}) or peer in (${idList});`,
          `delete from relay_private.installations where id in (${idList});`,
        )
      }
      if (createdInviteHashes.length > 0) {
        const invList = createdInviteHashes.map((h) => `decode('${h}','hex')`).join(',')
        statements.push(`delete from relay_private.invites where digest in (${invList});`)
      }
      if (createdAdminUuids.length > 0) {
        const uidList = createdAdminUuids.map((u) => `'${u}'`).join(',')
        statements.push(
          `delete from relay_private.audit where actor in (${uidList});`,
          `delete from relay_private.admins where id in (${uidList});`,
        )
      }
      const budgetConds = ["scope like 'authfail:%'"]
      for (const id of createdDeviceIds) budgetConds.push(`scope like 'device:${id}%'`)
      for (const u of createdAdminUuids) budgetConds.push(`scope like 'admin:${u}%'`)
      statements.push(`delete from relay_private.budgets where ${budgetConds.join(' or ')};`)
      if (statements.length) runSql(statements.join('\n'))
    } catch (cleanupErr) {
      console.error('SQL cleanup warning:', cleanupErr.message)
    }

    for (const uid of createdAuthUserIds) {
      try {
        await fetch(`${baseUrl}/auth/v1/admin/users/${uid}`, {
          method: 'DELETE',
          headers: { apikey: secretKey },
        })
      } catch (e) {
        console.error(`Auth user cleanup warning (${uid}):`, e.message)
      }
    }
  }
}

main().catch((err) => {
  console.error(err)
  process.exit(1)
})
