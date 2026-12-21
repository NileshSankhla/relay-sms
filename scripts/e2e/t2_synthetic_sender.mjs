#!/usr/bin/env node
/**
 * Runs an end-to-end synthetic sender against a configured test instance and checks
 * handling of stale push tokens.
 * Drives a real Android Play Store emulator running `in.relaysms.v2` (debug, Receiver mode) against
 * the hosted Supabase staging relay (`<staging-project-ref>`) and real Google FCM push.
 *
 * Usage:
 *   node scripts/e2e/t2_synthetic_sender.mjs --ref <staging-project-ref> [--google-services path/to/google-services.json]
 */
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { createHash, createHmac, randomBytes } from 'node:crypto'
import dns from 'node:dns'
import { existsSync, readdirSync, readFileSync, realpathSync } from 'node:fs'
import { readFile } from 'node:fs/promises'
import https from 'node:https'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { extractGoogleServicesConfig } from '../dev/setup_wizard.mjs'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.resolve(__dirname, '../..')
const ADB = process.env.ADB_BIN || `${process.env.HOME}/Android/Sdk/platform-tools/adb`
const SERIAL = process.env.ANDROID_SERIAL || 'emulator-5554'

export function isMainModule(metaUrl, entryArg = process.argv[1]) {
  if (!entryArg) return false
  const selfPath = fileURLToPath(metaUrl)
  try {
    return realpathSync(entryArg) === realpathSync(selfPath)
  } catch {
    return path.resolve(entryArg) === path.resolve(selfPath)
  }
}

function resolveSupabaseCli() {
  if (process.env.SUPABASE_CLI) return process.env.SUPABASE_CLI
  try {
    return execFileSync('which', ['supabase'], { encoding: 'utf8' }).trim()
  } catch {}
  const npxDir = path.join(process.env.HOME || '', '.npm/_npx')
  if (existsSync(npxDir)) {
    for (const sub of readdirSync(npxDir)) {
      const candidate = path.join(npxDir, sub, 'node_modules/@supabase/cli-linux-x64/bin/supabase')
      if (existsSync(candidate)) return candidate
    }
  }
  return 'supabase'
}
const ADMIN_ORIGIN = 'https://admin.relaysms.invalid'
const PKG = 'in.relaysms.v2'
const PROBE_COMPONENT = `${PKG}/in.relaysms.v2.T2HostedProbeActivity`
const RELAY_SECTION_COMPONENT = `${PKG}/in.relaysms.v2.ui.RelaySectionActivity`

const randHex = (n) => randomBytes(n).toString('hex')
const sha256Hex = (buf) => createHash('sha256').update(buf).digest('hex')
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

export function parseArgs(argv) {
  const out = {
    ref: null,
    googleServices: null,
    firebaseApiKey: null,
    firebaseAppId: null,
    firebaseSenderId: null,
    firebaseProjectId: null,
  }
  const flagValue = (idx, eqIdx, arg) => {
    const val = eqIdx > 0 ? arg.slice(eqIdx + 1) : argv[idx + 1]
    if (!val || val.startsWith('--')) throw Error(`Missing value for ${eqIdx > 0 ? arg.slice(0, eqIdx) : arg}`)
    return { val, advance: eqIdx > 0 ? 0 : 1 }
  }
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i]
    const eqIdx = arg.indexOf('=')
    const flag = eqIdx > 0 ? arg.slice(0, eqIdx) : arg
    if (flag === '--ref') {
      const { val, advance } = flagValue(i, eqIdx, arg); out.ref = val; i += advance
    } else if (flag === '--google-services') {
      const { val, advance } = flagValue(i, eqIdx, arg); out.googleServices = val; i += advance
    } else if (flag === '--firebase-api-key') {
      const { val, advance } = flagValue(i, eqIdx, arg); out.firebaseApiKey = val; i += advance
    } else if (flag === '--firebase-app-id') {
      const { val, advance } = flagValue(i, eqIdx, arg); out.firebaseAppId = val; i += advance
    } else if (flag === '--firebase-sender-id') {
      const { val, advance } = flagValue(i, eqIdx, arg); out.firebaseSenderId = val; i += advance
    } else if (flag === '--firebase-project-id') {
      const { val, advance } = flagValue(i, eqIdx, arg); out.firebaseProjectId = val; i += advance
    } else {
      throw Error(`Unknown arg: ${arg}`)
    }
  }
  return out
}

export function resolveFirebaseConfig(args = {}, env = process.env, rootDir = ROOT) {
  let apiKey = (args.firebaseApiKey || env.FIREBASE_API_KEY || '').trim()
  let appId = (args.firebaseAppId || env.FIREBASE_APP_ID || '').trim()
  let senderId = (args.firebaseSenderId || env.FIREBASE_SENDER_ID || '').trim()
  let projectId = (args.firebaseProjectId || env.FIREBASE_PROJECT_ID || '').trim()

  const explicitGs = (args.googleServices || env.GOOGLE_SERVICES_JSON || '').trim()
  const defaultGs = path.join(rootDir, 'google-services.json')
  const gsPath = explicitGs ? path.resolve(explicitGs) : (existsSync(defaultGs) ? defaultGs : null)
  if (gsPath) {
    if (!existsSync(gsPath)) {
      throw Error(`google-services.json not found: ${gsPath}`)
    }
    const parsed = extractGoogleServicesConfig(readFileSync(gsPath, 'utf8'))
    apiKey = apiKey || parsed.apiKey || ''
    appId = appId || parsed.appId || parsed.receiverAppId || parsed.senderAppId || ''
    senderId = senderId || parsed.senderId || ''
    projectId = projectId || parsed.projectId || ''
  }

  const localAdminPath = path.join(rootDir, 'admin', 'config.local.json')
  if ((!apiKey || !appId || !senderId || !projectId) && existsSync(localAdminPath)) {
    const localCfg = JSON.parse(readFileSync(localAdminPath, 'utf8'))
    const fb = localCfg?.firebase || {}
    apiKey = apiKey || String(fb.apiKey || '').trim()
    appId = appId || String(fb.appId || fb.receiverAppId || fb.senderAppId || '').trim()
    senderId = senderId || String(fb.senderId || '').trim()
    projectId = projectId || String(fb.projectId || '').trim()
  }

  if (!apiKey && !appId && !senderId && !projectId) return null
  if (!apiKey || !appId || !senderId || !projectId) {
    throw Error(
      'Incomplete Firebase configuration: provide all of firebaseApiKey, firebaseAppId, firebaseSenderId, and firebaseProjectId ' +
        '(or pass --google-services <path>)',
    )
  }
  return { apiKey, appId, senderId, projectId }
}

function generateTotp(base32Secret, stepSeconds = 30, digits = 6) {
  const alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567'
  const clean = base32Secret.toUpperCase().replace(/=+$/g, '').replace(/\s+/g, '')
  let value = 0
  let bits = 0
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

function sodiumCli(subcmd, args = []) {
  const out = execFileSync('python3', [path.join(ROOT, 'scripts/ci/sodium_cli.py'), subcmd, ...args], {
    encoding: 'utf8',
    stdio: ['ignore', 'pipe', 'pipe'],
  })
  return JSON.parse(out)
}

function adb(args, { allowFail = false } = {}) {
  try {
    return execFileSync(ADB, ['-s', SERIAL, ...args], {
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'pipe'],
      maxBuffer: 8 * 1024 * 1024,
    }).trim()
  } catch (e) {
    if (allowFail) return ''
    throw e
  }
}

function adbShell(cmd, opts = {}) {
  return adb(['shell', cmd], opts)
}

function uiDump() {
  adbShell('uiautomator dump /data/local/tmp/t2_uidump.xml', { allowFail: true })
  return adbShell('cat /data/local/tmp/t2_uidump.xml', { allowFail: true })
    .replace(/&(amp|quot|apos|lt|gt);/g, (entity, name) => ({
      amp: '&',
      quot: '"',
      apos: "'",
      lt: '<',
      gt: '>',
    })[name])
}

export function findUiNodeBounds(xml, patternOrPredicate, { exact = false, preferLast = false } = {}) {
  const nodes = xml.match(/<node [^>]+>/g) || []
  let matched = null
  for (const n of nodes) {
    let isMatch = false
    if (patternOrPredicate instanceof RegExp) {
      if (patternOrPredicate.global || patternOrPredicate.sticky) patternOrPredicate.lastIndex = 0
      isMatch = patternOrPredicate.test(n)
    } else if (typeof patternOrPredicate === 'string') {
      const textMatch = n.match(/\btext="([^"]*)"/)
      const nodeText = textMatch ? textMatch[1] : ''
      isMatch = exact
        ? nodeText === patternOrPredicate
        : nodeText.toLowerCase().includes(patternOrPredicate.toLowerCase())
    }
    if (!isMatch) continue
    const m = n.match(/bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/)
    if (m) {
      const cx = Math.floor((Number(m[1]) + Number(m[3])) / 2)
      const cy = Math.floor((Number(m[2]) + Number(m[4])) / 2)
      if (!preferLast) return [cx, cy]
      matched = [cx, cy]
    }
  }
  return matched
}

export function findUiNodeText(xml, patternOrPredicate) {
  const nodes = xml.match(/<node [^>]+>/g) || []
  for (const n of nodes) {
    let isMatch = false
    if (patternOrPredicate instanceof RegExp) {
      if (patternOrPredicate.global || patternOrPredicate.sticky) patternOrPredicate.lastIndex = 0
      isMatch = patternOrPredicate.test(n)
    } else if (typeof patternOrPredicate === 'string') {
      const textMatch = n.match(/\btext="([^"]*)"/)
      isMatch = (textMatch ? textMatch[1] : '') === patternOrPredicate
    }
    if (isMatch) {
      const m = n.match(/\btext="([^"]*)"/)
      return m ? m[1] : ''
    }
  }
  return null
}

async function replaceEditText(nodePattern, nextText, { hintText = '' } = {}) {
  await tapText(nodePattern, { scrollIfNeeded: true })
  await sleep(300)
  // Move cursor to end, select all, and delete pre-filled text (e.g., Build.MODEL).
  adbShell('input keyevent 123')
  adbShell('input keycombination 113 29', { allowFail: true })
  adbShell('input keyevent 67')
  await sleep(250)

  for (let pass = 0; pass < 3; pass++) {
    const current = findUiNodeText(uiDump(), nodePattern)
    if (!current || (hintText && current === hintText)) break
    const delCount = Math.min(48, Math.max(current.length + 4, 16))
    adbShell(`input keyevent 123 && i=0; while [ $i -lt ${delCount} ]; do input keyevent 67; i=$((i+1)); done`)
    await sleep(250)
  }

  adbShell(`input text ${nextText}`)
  await sleep(300)
}

function findBoundsCenter(xml, predicateRe) {
  return findUiNodeBounds(xml, predicateRe)
}

async function touchFingerOnPrompt(fingerId = 1) {
  await waitUiContains('biometric_prompt_constraint_layout', 15_000)
  await sleep(400)
  adb(['emu', 'finger', 'touch', String(fingerId)])
}

function hideImeIfOpen() {
  adbShell('if dumpsys input_method | grep -q mInputShown=true; then input keyevent 4; fi', { allowFail: true })
}

async function tapText(pattern, { timeoutMs = 12_000, scrollIfNeeded = false, exact = false, preferLast = false } = {}) {
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    const xml = uiDump()
    const pt = findUiNodeBounds(xml, pattern, { exact, preferLast })
    if (pt) {
      adbShell(`input tap ${pt[0]} ${pt[1]}`)
      await sleep(500)
      return true
    }
    hideImeIfOpen()
    if (scrollIfNeeded) {
      adbShell('input swipe 500 1400 500 700 250')
    }
    await sleep(600)
  }
  throw Error(`UI element matching ${String(pattern)} (exact=${exact}) not found within ${timeoutMs}ms`)
}

async function tapExactText(label, opts = {}) {
  return tapText(label, { ...opts, exact: true })
}

async function waitUiContains(substr, timeoutMs = 15_000) {
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    const xml = uiDump()
    if (xml.includes(substr)) return xml
    await sleep(600)
  }
  throw Error(`Timed out waiting for UI text: ${substr}`)
}

async function isScreenLocked() {
  const pol = adbShell('dumpsys window policy | grep -E "showing=|inputRestricted=" || true', { allowFail: true })
  return pol.includes('showing=true') || pol.includes('inputRestricted=true')
}

async function unlockWithPin() {
  for (let i = 0; i < 4; i++) {
    adbShell('input keyevent 224') // WAKEUP
    await sleep(450)
    if (!(await isScreenLocked())) return
    adbShell('input swipe 500 1800 500 400')
    await sleep(600)
    adbShell('input text 1234')
    await sleep(300)
    adbShell('input keyevent 66')
    await sleep(900)
    if (!(await isScreenLocked())) return
  }
  throw Error('Could not unlock Pixel_10a lockscreen with PIN 1234')
}

async function ensureFinger1Enrolled() {
  const cntStr = adbShell('dumpsys fingerprint | grep -oE "\\"count\\":[0-9]+" | head -n1 | cut -d: -f2', { allowFail: true })
  if (Number(cntStr || '0') >= 1) return
  adbShell('am start -a android.settings.FINGERPRINT_ENROLL')
  await sleep(1500)
  adbShell('input text 1234 && input keyevent 66')
  await sleep(1500)
  for (let i = 0; i < 10; i++) {
    const xml = uiDump()
    if (/Touch the sensor|Put your finger|Place your finger/i.test(xml)) break
    const pt = findBoundsCenter(xml, /(?:text|content-desc)="(?:More|I agree|Next|Start|Continue|Set up)"/i)
    if (pt) adbShell(`input tap ${pt[0]} ${pt[1]}`)
    await sleep(900)
  }
  for (let i = 0; i < 12; i++) {
    adb(['emu', 'finger', 'touch', '1'])
    await sleep(900)
    const xml = uiDump()
    if (/text="Done"|Fingerprint added/i.test(xml)) {
      const done = findBoundsCenter(xml, /(?:text|content-desc)="Done"/i)
      if (done) adbShell(`input tap ${done[0]} ${done[1]}`)
      await sleep(800)
      break
    }
  }
}

async function probe(phase, extras = {}, pattern = 'T2_') {
  adb(['logcat', '-c'])
  const args = ['am', 'start', '-n', PROBE_COMPONENT, '--es', 'phase', phase]
  for (const [k, v] of Object.entries(extras)) {
    args.push('--es', k, String(v))
  }
  adb(['shell', ...args])
  const deadline = Date.now() + 15_000
  while (Date.now() < deadline) {
    const logs = adb(['logcat', '-d', '-s', 'RelayT2Probe'], { allowFail: true })
    const lines = logs.split('\n').filter((l) => l.includes(pattern))
    if (lines.length > 0) return lines[lines.length - 1]
    await sleep(400)
  }
  throw Error(`Probe timed out waiting for ${pattern} (phase=${phase})`)
}

function parseKeyVals(line) {
  const out = {}
  for (const tok of line.trim().split(/\s+/)) {
    const idx = tok.indexOf('=')
    if (idx > 0) out[tok.slice(0, idx)] = tok.slice(idx + 1)
  }
  return out
}

function makeSupabaseRunner(ref, supabaseCli = resolveSupabaseCli()) {
  function fetchApiKeys() {
    const out = execFileSync(supabaseCli, ['projects', 'api-keys', `--remote=${ref}`, '--reveal', '-o', 'json'], {
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'pipe'],
      maxBuffer: 2 * 1024 * 1024,
    })
    const keys = JSON.parse(out)
    return {
      publishable: keys.find((k) => k.type === 'publishable')?.api_key || null,
      secret: keys.find((k) => k.type === 'secret')?.api_key || null,
    }
  }
  function runSql(sql, { readOnly = false } = {}) {
    const args = ['db', 'query', `--remote=${ref}`, '-o', 'json', readOnly ? '--read-only' : '--yes', sql]
    const out = execFileSync(supabaseCli, args, {
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'pipe'],
      maxBuffer: 4 * 1024 * 1024,
    })
    return JSON.parse(out).rows ?? []
  }
  return { fetchApiKeys, runSql }
}

function requestOnceHttps(urlStr, { method = 'POST', headers = {}, body } = {}) {
  return new Promise((resolve, reject) => {
    const u = new URL(urlStr)
    const req = https.request({
      protocol: u.protocol,
      hostname: u.hostname,
      port: u.port || 443,
      path: u.pathname + u.search,
      method,
      headers,
      family: 4,
      timeout: 25_000,
    }, (res) => {
      const chunks = []
      res.on('data', (c) => chunks.push(c))
      res.on('end', () => {
        const text = Buffer.concat(chunks).toString('utf8')
        let json = null
        try { json = text ? JSON.parse(text) : null } catch { json = null }
        resolve({ status: res.statusCode || 0, text, json })
      })
    })
    req.on('timeout', () => {
      const e = new Error('HTTPS request timeout')
      e.code = 'ETIMEDOUT'
      req.destroy(e)
    })
    req.on('error', reject)
    if (body !== undefined) req.write(body)
    req.end()
  })
}

async function httpJson(url, { method = 'POST', headers = {}, body } = {}) {
  const payload = body === undefined ? undefined : typeof body === 'string' ? body : JSON.stringify(body)
  let lastErr = null
  for (let attempt = 1; attempt <= 3; attempt++) {
    try {
      return await requestOnceHttps(url, { method, headers, body: payload })
    } catch (err) {
      lastErr = err
      const code = err?.cause?.code || err?.code || ''
      if (attempt < 3 && ['UND_ERR_CONNECT_TIMEOUT', 'ECONNRESET', 'ETIMEDOUT', 'UND_ERR_SOCKET', 'EAI_AGAIN'].includes(code)) {
        await sleep(1500 * attempt)
        continue
      }
      throw err
    }
  }
  throw lastErr
}

async function main() {
  dns.setDefaultResultOrder('ipv4first')
  const args = parseArgs(process.argv.slice(2))
  const allowlist = JSON.parse(await readFile(path.join(ROOT, 'scripts/ops/staging-allowlist.json'), 'utf8'))
  if (!args.ref || !allowlist.allowedStagingRefs?.includes(args.ref)) {
    throw Error(`Refusing to run: target ref "${args.ref}" is not in scripts/ops/staging-allowlist.json`)
  }
  console.log(`Target ref: ${args.ref} (verified against scripts/ops/staging-allowlist.json)`)

  // Verify emulator with Play Store & biometric ready
  const devices = adb(['devices'])
  assert(devices.includes(`${SERIAL}\tdevice`), `Emulator ${SERIAL} not online:\n${devices}`)
  assert(adbShell('pm path com.android.vending').includes('package:'), 'Play Store missing on emulator (H4/T2 requires Play Store image)')

  adbShell('cmd lock_settings clear --old 1234 || true', { allowFail: true })
  adbShell('cmd lock_settings set-pin 1234 || true', { allowFail: true })
  await unlockWithPin()
  adbShell('settings put global auto_time 1')
  await ensureFinger1Enrolled()

  const { fetchApiKeys, runSql } = makeSupabaseRunner(args.ref)
  const { publishable: publishableKey, secret: secretKey } = fetchApiKeys()
  assert(publishableKey && secretKey, 'Missing publishable/secret API keys for staging relay')

  const baseUrl = `https://${args.ref}.supabase.co`
  const relayUrl = `${baseUrl}/functions/v1/relay`
  const postRelay = async (p, bearer, body, extra = {}) => {
    const headers = { 'Content-Type': 'application/json', ...extra }
    if (bearer) headers.Authorization = `Bearer ${bearer}`
    return httpJson(`${relayUrl}${p}`, { method: 'POST', headers, body })
  }
  const postAdmin = (p, jwt, body) => postRelay(p, jwt, body, { Origin: ADMIN_ORIGIN })

  const createdDeviceIds = []
  const createdAuthUserIds = []
  const createdAdminUuids = []
  const createdInviteHashes = []

  const results = { passed: 0, checks: [] }
  async function check(name, fn) {
    const detail = await fn()
    results.passed++
    results.checks.push({ name, detail: detail || '' })
    console.log(`[PASS] ${name}${detail ? ` — ${detail}` : ''}`)
  }

  try {
    // 1. Provision synthetic admin MFA aal2 for test cleanup & invite/route approval
    const email = `t2-synth-admin-${randHex(6)}@relaysms.invalid`
    const password = `T2Synth!${randHex(10)}aA1`
    const uRes = await httpJson(`${baseUrl}/auth/v1/admin/users`, {
      method: 'POST',
      headers: { apikey: secretKey, 'Content-Type': 'application/json' },
      body: { email, password, email_confirm: true },
    })
    assert.equal(uRes.status, 200)
    const adminUid = uRes.json.id
    createdAuthUserIds.push(adminUid)
    runSql(`insert into relay_private.admins values ('${adminUid}') on conflict do nothing;`)
    createdAdminUuids.push(adminUid)

    const login = await httpJson(`${baseUrl}/auth/v1/token?grant_type=password`, {
      method: 'POST',
      headers: { apikey: publishableKey, 'Content-Type': 'application/json' },
      body: { email, password },
    })
    assert.equal(login.status, 200)
    const aal1 = login.json.access_token
    const fac = await httpJson(`${baseUrl}/auth/v1/factors`, {
      method: 'POST',
      headers: { apikey: publishableKey, Authorization: `Bearer ${aal1}`, 'Content-Type': 'application/json' },
      body: { factor_type: 'totp', friendly_name: 't2-' + randHex(3) },
    })
    assert.equal(fac.status, 200)
    const chal = await httpJson(`${baseUrl}/auth/v1/factors/${fac.json.id}/challenge`, {
      method: 'POST',
      headers: { apikey: publishableKey, Authorization: `Bearer ${aal1}`, 'Content-Type': 'application/json' },
      body: {},
    })
    const ver = await httpJson(`${baseUrl}/auth/v1/factors/${fac.json.id}/verify`, {
      method: 'POST',
      headers: { apikey: publishableKey, Authorization: `Bearer ${aal1}`, 'Content-Type': 'application/json' },
      body: { challenge_id: chal.json.id, code: generateTotp(fac.json.totp.secret) },
    })
    assert.equal(ver.status, 200)
    const adminJwt = ver.json.access_token

    // 2. Enroll Synthetic Sender S1
    const s1Inv = await postAdmin('/v2/admin/create-invite', adminJwt, { role: 'sender', label: 'SynthA55', ttl_minutes: 30 })
    assert.equal(s1Inv.status, 200)
    createdInviteHashes.push(sha256Hex(Buffer.from(s1Inv.json.invite, 'hex')))
    const s1Entropy = randomBytes(32)
    const s1Bearer = s1Entropy.toString('base64url')
    const s1Enr = await postRelay('/v2/enroll', null, { invite: s1Inv.json.invite, credential_hash: sha256Hex(s1Entropy) })
    assert.equal(s1Enr.status, 200)
    const s1Id = s1Enr.json.id
    createdDeviceIds.push(s1Id)
    const s1Keys = sodiumCli('keygen')

    // 3. Create Receiver invite & seed InstanceConfig + reset emulator app state cleanly
    const emuLabel = 'EmuA35-T2-' + randHex(3)
    const rInv = await postAdmin('/v2/admin/create-invite', adminJwt, { role: 'receiver', label: emuLabel, ttl_minutes: 30 })
    assert.equal(rInv.status, 200)
    createdInviteHashes.push(sha256Hex(Buffer.from(rInv.json.invite, 'hex')))

    // Seed InstanceConfig BEFORE reset: configure_instance sets AppMode.RECEIVER, and reset restores
    // AppMode.UNCONFIGURED while keeping relay_config/instance_config.json intact so Step 1's Enroll button is enabled.
    const firebaseConfig = resolveFirebaseConfig(args)
    if (firebaseConfig) {
      await probe('configure_instance', {
        relay_url: `${relayUrl}/`,
        supabase_url: baseUrl,
        supabase_key: publishableKey,
        firebase_api_key: firebaseConfig.apiKey,
        firebase_app_id: firebaseConfig.appId,
        firebase_sender_id: firebaseConfig.senderId,
        firebase_project_id: firebaseConfig.projectId,
      }, 'T2_CONFIG_OK')
    } else {
      const existingCfg = adbShell(
        `run-as ${PKG} ls no_backup/relay_config/instance_config.json >/dev/null 2>&1 && echo YES || true`,
        { allowFail: true },
      )
      if (!existingCfg.includes('YES')) {
        throw Error(
          'Missing InstanceConfig on clean install: pass --google-services <path> ' +
            '(or GOOGLE_SERVICES_JSON / FIREBASE_API_KEY, FIREBASE_APP_ID, FIREBASE_SENDER_ID, FIREBASE_PROJECT_ID)',
        )
      }
    }

    await probe('reset', {}, 'T2_RESET_OK')
    adbShell(`am force-stop ${PKG}`, { allowFail: true })
    adbShell(`pm grant ${PKG} android.permission.POST_NOTIFICATIONS`, { allowFail: true })
    adbShell(`pm grant ${PKG} android.permission.CAMERA`, { allowFail: true })

    let rId = null
    let rKeys = null
    let rQrPayload = null

    await check('T2 Step 1: Enroll real emulator receiver with Option B biometric & real FCM token', async () => {
      const fbCfg = firebaseConfig || JSON.parse(
        adbShell(`run-as ${PKG} cat no_backup/relay_config/instance_config.json`),
      )
      const setupObj = {
        v: 1,
        role: 'receiver',
        relayUrl: `${relayUrl}/`,
        supabaseUrl: baseUrl,
        supabasePublishableKey: publishableKey,
        firebaseApiKey: fbCfg.firebaseApiKey || fbCfg.apiKey,
        firebaseAppId: fbCfg.firebaseAppId || fbCfg.appId,
        firebaseSenderId: fbCfg.firebaseSenderId || fbCfg.senderId,
        firebaseProjectId: fbCfg.firebaseProjectId || fbCfg.projectId,
        inviteToken: rInv.json.invite,
      }
      const setupUri = `relaysms://setup#c=${Buffer.from(JSON.stringify(setupObj), 'utf8').toString('base64url')}`
      adbShell(`am start -a android.intent.action.VIEW -d '${setupUri}' -n ${RELAY_SECTION_COMPONENT}`)
      await waitUiContains('Role: Receiver')
      await replaceEditText(/resource-id="in\.relaysms\.v2:id\/relay_device_name_input"/, emuLabel, {
        hintText: 'Device Name',
      })
      hideImeIfOpen()
      await tapExactText('Finish Setup', { scrollIfNeeded: true })
      await touchFingerOnPrompt(1)

      let st = null
      const deadline = Date.now() + 25_000
      while (Date.now() < deadline) {
        const line = await probe('dump_status', {}, 'T2_STATUS')
        st = parseKeyVals(line)
        if (st.phase === 'READY' && st.push === 'true') break
        await sleep(1000)
      }
      assert.equal(st?.phase, 'READY', `Receiver did not reach READY: ${JSON.stringify(st)}`)
      assert.equal(st?.push, 'true', `Receiver FCM token not registered on relay: ${JSON.stringify(st)}`)

      const rows = runSql(
        `select id from relay_private.installations where label='${emuLabel}' limit 1;`,
        { readOnly: true },
      )
      assert.equal(rows.length, 1)
      rId = rows[0].id
      createdDeviceIds.push(rId)
      const pt = runSql(`select count(*)::int as n from relay_private.push_tokens where owner_id='${rId}';`, { readOnly: true })
      assert.equal(pt[0].n, 1, 'Expected real emulator FCM token stored in relay_private.push_tokens')
      return `rId=${rId.slice(0, 8)} backing=${st.backing} fcmTokenRow=1`
    })

    await check('T2 Step 2: Bilateral QR pairing via ZXing Bitmap, confirm & approve route', async () => {
      const challengeNonce = randHex(16)
      const sQr = {
        v: 2,
        role: 'sender',
        id: s1Id,
        sign_pk: s1Keys.sign_pk,
        box_pk: s1Keys.box_pk,
        origin: baseUrl,
        label: 'SynthA55',
        nonce: challengeNonce,
      }
      const line = await probe('scan_sender_qr', {
        sender_qr_b64: Buffer.from(JSON.stringify(sQr), 'utf8').toString('base64'),
      }, 'T2_QR_READY')
      const kv = parseKeyVals(line)
      const replyBytes = Buffer.from(kv.reply_b64, 'base64')
      rQrPayload = JSON.parse(replyBytes.toString('utf8'))
      assert.equal(rQrPayload.v, 2)
      assert.equal(rQrPayload.role, 'receiver')
      assert.equal(rQrPayload.id, rId)
      assert.equal(rQrPayload.nonce, challengeNonce)
      const expectedFp = sodiumCli('fp', [rQrPayload.sign_pk, rQrPayload.box_pk]).fp
      assert.equal(expectedFp, kv.self_fp)
      assert.equal(s1Keys.fp, kv.peer_fp)
      rKeys = { sign_pk: rQrPayload.sign_pk, box_pk: rQrPayload.box_pk, fp: expectedFp }

      // Open Pair / Manage devices from RelaySectionActivity and tap Confirm Codes Match
      adbShell(`am start -n ${RELAY_SECTION_COMPONENT}`)
      await tapText(/content-desc="More options"/i)
      await tapExactText('Pair / Manage devices')
      await waitUiContains('Verify Safety Codes Match')
      await tapExactText('Confirm Codes Match', { scrollIfNeeded: true })
      await waitUiContains('Waiting for Admin Route Approval')

      // Synthetic sender confirms + admin approves route on hosted relay
      const nonceHash = sha256Hex(Buffer.from(challengeNonce, 'hex'))
      const sc = await postRelay('/v2/pair/confirm', s1Bearer, {
        peer_id: rId,
        nonce_hash: nonceHash,
        self_fp: s1Keys.fp,
        peer_fp: rKeys.fp,
      })
      assert.equal(sc.status, 200)
      const adm = await postAdmin('/v2/admin/approve-route', adminJwt, {
        sender: s1Id,
        receiver: rId,
        nonce_hash: nonceHash,
        sender_fp: s1Keys.fp,
        receiver_fp: rKeys.fp,
      })
      assert.equal(adm.status, 200)
      await tapExactText('Done')
      adbShell('input keyevent 4') // Return to RelaySectionActivity
      return `paired route ${s1Id.slice(0, 8)} -> ${rId.slice(0, 8)} active`
    })

    // Window #1: open 5 min, verify ForegroundService, receive window grant on synthetic sender, send ack
    let win1Grant = null
    let baselineWakes = 0

    await check('T2 Step 3: Receiver opens 5m window (Option B biometric + ForegroundService) & synthetic sender verifies + acks', async () => {
      await waitUiContains('Relay Receiving')
      await tapExactText('5 min')
      await tapExactText('Relay Receiving')
      await touchFingerOnPrompt(1)
      await waitUiContains('Active')

      // Confirm ForegroundService running on emulator
      const svcs = adbShell(`dumpsys activity services ${PKG}/.receiver.WindowForegroundService`)
      assert(svcs.includes('WindowForegroundService'), 'WindowForegroundService not active while window open')

      // Sender polls hosted /v2/mailbox/list until window blob appears
      let winMeta = null
      for (let i = 0; i < 15; i++) {
        const l = await postRelay('/v2/mailbox/list', s1Bearer, {})
        assert.equal(l.status, 200)
        winMeta = l.json.blobs.find((b) => b.kind === 'window' && b.from === rId)
        if (winMeta) break
        await sleep(800)
      }
      assert(winMeta, 'Synthetic sender never received window grant blob from hosted relay')
      const fetched = await postRelay('/v2/mailbox/fetch', s1Bearer, { id: winMeta.id })
      assert.equal(fetched.status, 200)
      win1Grant = sodiumCli('open-window', [
        '--receiver-box-pk', s1Keys.box_pk,
        '--receiver-box-sk', s1Keys.box_sk,
        '--signer-sign-pk', rKeys.sign_pk,
        '--blob-hex', fetched.json.blob,
      ])
      assert.equal(win1Grant.type, 1)
      assert.equal(win1Grant.sender, s1Id)
      assert.equal(win1Grant.receiver, rId)
      assert.equal((await postRelay('/v2/mailbox/ack', s1Bearer, { id: winMeta.id })).status, 200)

      // Send ack blob back to receiver
      const nowMs = Date.now()
      const ackBlob = sodiumCli('build-ack', [
        '--sender-id', s1Id,
        '--receiver-id', rId,
        '--grant-id', win1Grant.grant_id,
        '--seq', String(win1Grant.seq),
        '--created-ms', String(nowMs),
        '--expires-ms', String(win1Grant.expires_at_ms),
        '--receiver-box-pk', rKeys.box_pk,
        '--sender-sign-sk', s1Keys.sign_sk,
      ])
      assert.equal((await postRelay('/v2/mailbox/send', s1Bearer, {
        to: rId,
        kind: 'ack',
        client_msg_id: randHex(16),
        blob: ackBlob.blob_hex,
      })).status, 200)

      const st = parseKeyVals(await probe('dump_status', {}, 'T2_STATUS'))
      baselineWakes = Number(st.wakes || '0')
      adbShell(`am start -n ${RELAY_SECTION_COMPONENT}`)
      await sleep(700)
      return `grant=${win1Grant.grant_id.slice(0, 8)} seq=${win1Grant.seq}`
    })

    // Helper to send a message as S1 and return blobHex
    async function sendSyntheticMsg(bodyText, { addr = 'VK-T2SMS', grantId = win1Grant.grant_id, createdMs = Date.now(), expiresMs = Date.now() + 300_000, tamper = false } = {}) {
      const msgId = randHex(16)
      const built = sodiumCli('build-msg', [
        '--sender-id', s1Id,
        '--receiver-id', rId,
        '--msg-id', msgId,
        '--grant-id', grantId,
        '--created-ms', String(createdMs),
        '--expires-ms', String(expiresMs),
        '--receiver-fp', rKeys.fp,
        '--receiver-box-pk', rKeys.box_pk,
        '--sender-sign-sk', s1Keys.sign_sk,
        '--address', addr,
        '--body', bodyText,
      ])
      let blobHex = built.blob_hex
      if (tamper) {
        const bytes = Buffer.from(blobHex, 'hex')
        bytes[Math.floor(bytes.length / 2)] ^= 0xff
        blobHex = bytes.toString('hex')
      }
      const res = await postRelay('/v2/mailbox/send', s1Bearer, {
        to: rId,
        kind: 'msg',
        client_msg_id: randHex(16),
        blob: blobHex,
      })
      return { res, blobHex, msgId }
    }

    let firstBlobHex = null
    let baselineRejected = 0
    let baselineDelivered = 0

    async function assertRejectedIncrease(label) {
      await sleep(1200)
      await probe('sync_now', {}, 'T2_SYNC_OK')
      const deadline = Date.now() + 10_000
      let st = null
      while (Date.now() < deadline) {
        st = parseKeyVals(await probe('dump_status', {}, 'T2_STATUS'))
        if (Number(st.rejected) > baselineRejected) break
        await sleep(800)
      }
      assert.equal(Number(st.delivered), baselineDelivered, `${label}: rejected blob must not increment delivered (${JSON.stringify(st)})`)
      assert(Number(st.rejected) > baselineRejected, `${label}: expected cumulative rejected > ${baselineRejected}, got ${st.rejected}`)
      baselineRejected = Number(st.rejected)
      return st
    }

    await check('T2 Case 1: Message inside open window delivered via REAL FCM push & shown in UI', async () => {
      const pre = parseKeyVals(await probe('dump_status', {}, 'T2_STATUS'))
      baselineDelivered = Number(pre.delivered || '0')
      baselineRejected = Number(pre.rejected || '0')
      const sent = await sendSyntheticMsg('T2-OTP-112233')
      assert.equal(sent.res.status, 200)
      firstBlobHex = sent.blobHex
      await waitUiContains('T2-OTP-112233', 20_000)
      const st = parseKeyVals(await probe('dump_status', {}, 'T2_STATUS'))
      assert(Number(st.wakes) > baselineWakes, `Expected real FCM wake count > ${baselineWakes}, got ${st.wakes}`)
      assert(Number(st.delivered) > baselineDelivered)
      baselineWakes = Number(st.wakes)
      baselineDelivered = Number(st.delivered)
      adbShell(`am start -n ${RELAY_SECTION_COMPONENT}`)
      await tapExactText('Clear', { scrollIfNeeded: true })
      await waitUiContains('Active — waiting for relayed SMS')
      return `fcmWakes=${st.wakes} delivered=${baselineDelivered} code displayed & cleared`
    })

    await check('T2 Case 2: Replayed message blob rejected cleanly & never shown', async () => {
      const rep = await postRelay('/v2/mailbox/send', s1Bearer, {
        to: rId,
        kind: 'msg',
        client_msg_id: randHex(16),
        blob: firstBlobHex,
      })
      assert.equal(rep.status, 200)
      const st = await assertRejectedIncrease('Replay')
      adbShell(`am start -n ${RELAY_SECTION_COMPONENT}`)
      const xml = uiDump()
      assert(!xml.includes('T2-OTP-112233'), 'Replayed code appeared in UI!')
      return `rejected=${st.rejected}`
    })

    await check('T2 Case 3: Tampered ciphertext blob rejected cleanly & never shown', async () => {
      const tamp = await sendSyntheticMsg('T2-TAMPER-0000', { tamper: true })
      assert.equal(tamp.res.status, 200)
      const st = await assertRejectedIncrease('Tampered')
      adbShell(`am start -n ${RELAY_SECTION_COMPONENT}`)
      assert(!uiDump().includes('T2-TAMPER-0000'))
      return `rejected=${st.rejected}`
    })

    await check('T2 Case 4: Real FCM wake while app in BACKGROUND + generic notification has NO secret', async () => {
      adbShell('input keyevent 3') // HOME -> background
      await sleep(1500)
      const sent = await sendSyntheticMsg('T2-BG-334455', { addr: 'SECRET-SENDER' })
      assert.equal(sent.res.status, 200)

      // Poll dumpsys notification strictly WITHOUT launching any Activity while backgrounded.
      let notifDump = ''
      const deadline = Date.now() + 35_000
      while (Date.now() < deadline) {
        notifDump = adbShell('dumpsys notification --noredact || dumpsys notification', { allowFail: true })
        if (notifDump.includes(PKG) && notifDump.includes('Relayed SMS ready')) break
        await sleep(1000)
      }
      if (!notifDump.includes('Relayed SMS ready')) {
        const fgs = adbShell(`dumpsys activity services ${PKG}/.receiver.WindowForegroundService`, { allowFail: true })
        const mb = runSql(`select id, kind, length(blob) as blen from relay_private.mailbox where dst='${rId}';`, { readOnly: true })
        const stDbg = await probe('dump_status', {}, 'T2_STATUS').catch((e) => String(e))
        throw Error(`Background FCM wake did not post generic notification; st=[${stDbg}] mailbox=${JSON.stringify(mb)} fgs=${fgs.slice(0, 260)}`)
      }
      assert(!notifDump.includes('334455'), 'OTP leaked into Notification dump!')
      assert(!notifDump.includes('SECRET-SENDER'), 'Sender address leaked into Notification dump!')

      adbShell(`am start -n ${RELAY_SECTION_COMPONENT}`)
      await waitUiContains('T2-BG-334455', 10_000)
      await tapExactText('Clear', { scrollIfNeeded: true })
      const st = parseKeyVals(await probe('dump_status', {}, 'T2_STATUS'))
      assert(Number(st.wakes) > baselineWakes, `Expected background fcmWakes > ${baselineWakes}, got ${st.wakes}`)
      baselineWakes = Number(st.wakes)
      baselineDelivered = Number(st.delivered)
      return `background fcmWakes=${baselineWakes} generic notif clean`
    })

    await check('FIX-3 Process death + FCM wake restores WindowForegroundService notification & 15s poll', async () => {
      adbShell('input keyevent 3') // HOME -> background before killing process
      await sleep(1200)
      const beforeNotif = adbShell('dumpsys notification --noredact || dumpsys notification', { allowFail: true })
      assert(beforeNotif.includes('Relay consent window open'), 'Expected active Relay consent window open notification before kill')
      const oldPid = adbShell(`pidof -s ${PKG}`, { allowFail: true }).trim()
      assert(oldPid, 'Expected live receiver PID before kill')

      adbShell('logcat -c')
      adbShell(`run-as ${PKG} kill -9 ${oldPid}`)
      await sleep(800)
      const afterKillNotif = adbShell('dumpsys notification --noredact || dumpsys notification', { allowFail: true })
      assert(!afterKillNotif.includes('Relay consent window open'), 'Window notification still present immediately after process death!')

      // Send high-priority FCM wake via hosted relay while process is dead.
      const wakeMsg = await sendSyntheticMsg('T2-FIX3-445566', { addr: 'FIX3-PUSH' })
      assert.equal(wakeMsg.res.status, 200)

      let notifRestored = ''
      const deadlineNotif = Date.now() + 35_000
      while (Date.now() < deadlineNotif) {
        notifRestored = adbShell('dumpsys notification --noredact || dumpsys notification', { allowFail: true })
        if (notifRestored.includes('Relay consent window open') && notifRestored.includes('Relayed SMS ready')) break
        await sleep(800)
      }
      assert(notifRestored.includes('Relay consent window open'), 'Window indicator notification did not return after FCM wake!')
      assert(notifRestored.includes('Relayed SMS ready'), 'Code notification did not arrive after FCM wake!')

      // Prove restored 15-second WindowForegroundService poll ticks on the revived PID.
      let pollLog = ''
      const deadlinePoll = Date.now() + 25_000
      while (Date.now() < deadlinePoll) {
        pollLog = adbShell('logcat -d -s RelayWindowFGS', { allowFail: true })
        if (/WFS_POLL_TICK count=\d+ open=1/.test(pollLog)) break
        await sleep(1000)
      }
      assert(/WFS_POLL_TICK count=\d+ open=1/.test(pollLog), `Restored 15s poll tick not observed in logcat: ${pollLog}`)
      const newPid = adbShell(`pidof -s ${PKG}`, { allowFail: true }).trim()
      assert(newPid && newPid !== oldPid, `Expected revived process PID != ${oldPid}, got '${newPid}'`)

      // Clear delivered code & sync new in-process counters before Case 5.
      adbShell(`am start -n ${RELAY_SECTION_COMPONENT}`)
      await waitUiContains('T2-FIX3-445566', 10_000)
      await tapExactText('Clear', { scrollIfNeeded: true })
      const st = parseKeyVals(await probe('dump_status', {}, 'T2_STATUS'))
      assert(Number(st.wakes) >= 1, `Expected revived process fcmWakes >= 1, got ${st.wakes}`)
      assert(Number(st.open) === 1, `Expected revived process open=1, got ${st.open}`)
      baselineWakes = Number(st.wakes)
      baselineDelivered = Number(st.delivered)
      baselineRejected = Number(st.rejected)
      return `killed pid=${oldPid} -> FCM revived pid=${newPid} notif=restored poll=WFS_POLL_TICK`
    })

    await check('T2 Case 5: Real FCM wake while SCREEN LOCKED + VISIBILITY_SECRET lockscreen + PIN unlock reveals code', async () => {
      adbShell('input keyevent 223') // SLEEP -> lock device
      await sleep(1800)
      assert(await isScreenLocked(), 'Expected device to be locked before sending locked-screen FCM wake')
      const sent = await sendSyntheticMsg('T2-LOCK-556677', { addr: 'BANK-LOCK' })
      assert.equal(sent.res.status, 200)

      // Poll dumpsys notification strictly while device remains locked (no Activity launched).
      let notifDump = ''
      const deadline = Date.now() + 45_000
      while (Date.now() < deadline) {
        notifDump = adbShell('dumpsys notification --noredact || dumpsys notification', { allowFail: true })
        if (notifDump.includes(PKG) && notifDump.includes('Relayed SMS ready')) break
        await sleep(1000)
      }
      if (!notifDump.includes('Relayed SMS ready')) {
        const fgs = adbShell(`dumpsys activity services ${PKG}/.receiver.WindowForegroundService`, { allowFail: true })
        const mb = runSql(`select id, kind, length(blob) as blen from relay_private.mailbox where dst='${rId}';`, { readOnly: true })
        const stDbg = await probe('dump_status', {}, 'T2_STATUS').catch((e) => String(e))
        throw Error(`Locked-screen FCM wake did not decrypt & post generic alert; st=[${stDbg}] mailbox=${JSON.stringify(mb)} fgs=${fgs.slice(0, 260)}`)
      }
      assert(!notifDump.includes('556677'), 'OTP leaked in locked-screen notifications!')
      assert(!notifDump.includes('BANK-LOCK'), 'Address leaked in locked-screen notifications!')

      await unlockWithPin()
      adbShell(`am start -n ${RELAY_SECTION_COMPONENT}`)
      await waitUiContains('T2-LOCK-556677', 10_000)
      await tapExactText('Clear', { scrollIfNeeded: true })
      const st = parseKeyVals(await probe('dump_status', {}, 'T2_STATUS'))
      assert(Number(st.wakes) > baselineWakes, `Expected locked-screen fcmWakes > ${baselineWakes}, got ${st.wakes}`)
      baselineWakes = Number(st.wakes)
      baselineDelivered = Number(st.delivered)
      return `locked fcmWakes=${baselineWakes} box key decrypted without unlock`
    })

    await check('T2 Case 6: Message created after natural 5-minute window expiry is rejected', async () => {
      const waitMs = Math.max(0, win1Grant.expires_at_ms - Date.now()) + 6000
      console.log(`Waiting ${Math.ceil(waitMs / 1000)}s for Window #1 natural 5-min expiry...`)
      await sleep(waitMs)
      const st = parseKeyVals(await probe('dump_status', {}, 'T2_STATUS'))
      assert.equal(Number(st.open), 0, `Expected open=0 after expiry, got ${JSON.stringify(st)}`)
      const exp = await sendSyntheticMsg('T2-EXP-778899', { createdMs: win1Grant.expires_at_ms + 1000 })
      assert.equal(exp.res.status, 200)
      const sy = await assertRejectedIncrease('Expired')
      adbShell(`am start -n ${RELAY_SECTION_COMPONENT}`)
      assert(!uiDump().includes('T2-EXP-778899'))
      return `rejected=${sy.rejected}`
    })

    await check('T2 Case 7: Message created after explicit Close button is rejected & never shown', async () => {
      await unlockWithPin()
      adbShell(`am start -n ${RELAY_SECTION_COMPONENT}`)
      await tapExactText('5 min')
      await tapExactText('Relay Receiving')
      await touchFingerOnPrompt(1)
      await waitUiContains('Active')

      let win2Meta = null
      for (let i = 0; i < 15; i++) {
        const l = await postRelay('/v2/mailbox/list', s1Bearer, {})
        win2Meta = l.json.blobs.find((b) => b.kind === 'window' && b.from === rId)
        if (win2Meta) break
        await sleep(800)
      }
      assert(win2Meta)
      const w2Fetch = await postRelay('/v2/mailbox/fetch', s1Bearer, { id: win2Meta.id })
      const w2Grant = sodiumCli('open-window', [
        '--receiver-box-pk', s1Keys.box_pk,
        '--receiver-box-sk', s1Keys.box_sk,
        '--signer-sign-pk', rKeys.sign_pk,
        '--blob-hex', w2Fetch.json.blob,
      ])
      await postRelay('/v2/mailbox/ack', s1Bearer, { id: win2Meta.id })

      await tapExactText('Relay Receiving')
      await touchFingerOnPrompt(1)
      await waitUiContains('Off •')
      const afterClose = await sendSyntheticMsg('T2-CLOSED-990011', {
        grantId: w2Grant.grant_id,
        createdMs: Date.now() + 2000,
      })
      assert.equal(afterClose.res.status, 200)
      const sy = await assertRejectedIncrease('AfterClose')
      adbShell(`am start -n ${RELAY_SECTION_COMPONENT}`)
      assert(!uiDump().includes('T2-CLOSED-990011'))
      return `after-close rejected=${sy.rejected}`
    })

    await check('T2 Case 8: Unpaired / revoked sender rejected on hosted relay & receiver control sync', async () => {
      const rev = await postAdmin('/v2/admin/revoke-installation', adminJwt, { id: s1Id })
      assert.equal(rev.status, 200)
      const sy = parseKeyVals(await probe('sync_now', {}, 'T2_SYNC_OK'))
      assert.equal(Number(sy.open), 0)
      const sendAfter = await sendSyntheticMsg('T2-REVOKED-000', { grantId: randHex(16) })
      assert.equal(sendAfter.res.status, 401)
      adbShell(`am start -n ${RELAY_SECTION_COMPONENT}`)
      await tapExactText('Pair Device')
      const pairedAfter = uiDump()
      assert(pairedAfter.includes('No paired devices yet.'), 'Revoked peer still shown in Pair screen after peer_revoked control!')
      return 'sender 401 revoked + peer_revoked control unpinned peer'
    })

    await check('T3 Stale FCM token on live emulator: hosted Google rejection deletes token & receiver re-registers', async () => {
      // Create temporary sender S2 routed to R to trigger real Google FCM invalid-token drop on R
      const s2Inv = await postAdmin('/v2/admin/create-invite', adminJwt, { role: 'sender', label: 'StalePushTest', ttl_minutes: 5 })
      createdInviteHashes.push(sha256Hex(Buffer.from(s2Inv.json.invite, 'hex')))
      const s2Ent = randomBytes(32)
      const s2Bearer = s2Ent.toString('base64url')
      const s2Enr = await postRelay('/v2/enroll', null, { invite: s2Inv.json.invite, credential_hash: sha256Hex(s2Ent) })
      const s2Id = s2Enr.json.id
      createdDeviceIds.push(s2Id)
      const nh = randHex(32)
      await postRelay('/v2/pair/confirm', s2Bearer, { peer_id: rId, nonce_hash: nh, self_fp: 'aa'.repeat(16), peer_fp: rKeys.fp })
      runSql(`insert into relay_private.confirmations values ('${rId}','${s2Id}',decode('${nh}','hex'),'${rKeys.fp}','${'aa'.repeat(16)}') on conflict do nothing;`)
      assert.equal((await postAdmin('/v2/admin/approve-route', adminJwt, { sender: s2Id, receiver: rId, nonce_hash: nh, sender_fp: 'aa'.repeat(16), receiver_fp: rKeys.fp })).status, 200)

      const stale = 'invalid-emu-fcm-token-' + randHex(6)
      runSql(`update relay_private.push_tokens set token='${stale}' where owner_id='${rId}';`)
      const sendRes = await postRelay('/v2/mailbox/send', s2Bearer, {
        to: rId,
        kind: 'msg',
        client_msg_id: randHex(16),
        blob: '02' + 'ab'.repeat(217),
      })
      assert.equal(sendRes.status, 200)
      const dropped = runSql(`select count(*)::int as n from relay_private.push_tokens where owner_id='${rId}';`, { readOnly: true })
      assert.equal(dropped[0].n, 0, 'Stale FCM token was not deleted after real Google rejection')

      const repLine = await probe('repair_token', {}, 'T2_REPAIR_TOKEN')
      assert(repLine.includes('ok=true'), `Failed to repair token: ${repLine}`)
      const restored = runSql(`select count(*)::int as n from relay_private.push_tokens where owner_id='${rId}';`, { readOnly: true })
      assert.equal(restored[0].n, 1, 'Repaired real FCM token missing from relay_private.push_tokens')
      return 'stale token dropped (1->0) then repaired (0->1)'
    })

    console.log(`\nT2/T3 HOSTED+EMULATOR SUMMARY: passed=${results.passed}, failed=0`)
  } catch (err) {
    console.error('--- T2 FAILURE DIAGNOSTICS (before reset) ---')
    console.error('Logcat FCM/Relay:', adb(['logcat', '-d', '-s', 'RelayT2Probe', 'FirebaseMessaging', 'GCM', 'AndroidRuntime'], { allowFail: true }).slice(-2500))
    throw err
  } finally {
    await probe('reset', {}, 'T2_RESET_OK').catch(() => {})
    const stmts = []
    if (createdDeviceIds.length > 0) {
      const idList = createdDeviceIds.map((x) => `'${x}'`).join(',')
      stmts.push(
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
      stmts.push(`delete from relay_private.invites where digest in (${invList});`)
    }
    if (createdAdminUuids.length > 0) {
      const uList = createdAdminUuids.map((u) => `'${u}'`).join(',')
      stmts.push(`delete from relay_private.audit where actor in (${uList});`, `delete from relay_private.admins where id in (${uList});`)
    }
    const bud = ["scope like 'authfail:%'"]
    createdDeviceIds.forEach((id) => bud.push(`scope like 'device:${id}%'`))
    createdAdminUuids.forEach((u) => bud.push(`scope like 'admin:${u}%'`))
    stmts.push(`delete from relay_private.budgets where ${bud.join(' or ')};`)
    if (stmts.length) runSql(stmts.join('\n'))
    for (const uid of createdAuthUserIds) {
      await httpJson(`${baseUrl}/auth/v1/admin/users/${uid}`, { method: 'DELETE', headers: { apikey: secretKey } }).catch(() => {})
    }
  }
}

if (isMainModule(import.meta.url)) {
  main().catch((err) => {
    console.error(err)
    process.exit(1)
  })
}
