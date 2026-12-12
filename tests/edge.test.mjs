import test from 'node:test'
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import { generateKeyPair, SignJWT } from 'jose'
import { PGlite } from '@electric-sql/pglite'
import { pgcrypto } from '@electric-sql/pglite/contrib/pgcrypto'
import { adminVerifier, createHandler } from '../backend/supabase/functions/relay/handler.mjs'

const issuer='https://fixture.invalid/auth/v1'
const adminId='00000000-0000-4000-8000-000000000001'
const outsider='00000000-0000-4000-8000-000000000002'
const id=(n)=>n.toString(16).padStart(32,'0')
const routes=new Map([
 ['/v2/admin/create-invite',{role:'sender',label:'demo'}],['/v2/admin/approve-route',{sender:id(1),receiver:id(2),nonce_hash:'00'.repeat(32),sender_fp:id(1),receiver_fp:id(2)}],
 ['/v2/push-token',{token:'demo'}],['/v2/mailbox/list',{}],['/v2/mailbox/ack',{id:id(99)}],
 ['/v2/pair/confirm',{peer_id:id(1),nonce_hash:'ab'.repeat(32),self_fp:id(2),peer_fp:id(1)}],
 ['/v2/enroll',{invite:'ab'.repeat(32),credential_hash:'ab'.repeat(32)}],
 ['/health',null],['/v2/mailbox/control-ack',{ids:[]}],['/v2/admin/registry',{}],['/v2/admin/audit-list',{}],
 ['/v2/admin/close-window',{sender:id(1),receiver:id(2)}],['/v2/admin/unpair',{sender:id(1),receiver:id(2)}],
 ['/v2/admin/revoke-installation',{id:id(99)}]
])
const generic={error:'request_failed'}
test('HTTP contract and actor matrix against injected single-session SQL',async t=>{
 const db=new PGlite({extensions:{pgcrypto}})
 t.after(()=>db.close())
 await db.exec('create role anon;create role authenticated;create role service_role;')
 for(const f of ['202612070001_controls','202612070003_transfer','202612090001_drop_stale_push_token','202612120001_invite_and_deploy_fixes']){
   await db.exec(await readFile(new URL(`../backend/supabase/migrations/${f}.sql`,import.meta.url),'utf8'))
 }
 await db.query('insert into relay_private.admins values ($1)',[adminId])
 const tokens={anonymous:null}
 for(const [n,actor,role] of [[1,'sender','sender'],[2,'receiver','receiver'],[3,'otherPeer','receiver'],[4,'revoked','sender']]){
   const raw=Buffer.alloc(32,n)
   tokens[actor]=raw.toString('base64url')
   await db.query('insert into relay_private.installations values ($1,$2,$3,$4,$5)',[id(n),role,actor,actor==='revoked'?null:createHash('sha256').update(raw).digest(),actor==='revoked'])
 }
 const {privateKey,publicKey}=await generateKeyPair('ES256')
 async function signed(sub,aal,iss=issuer,exp='10m'){
   return new SignJWT({role:'authenticated',aal}).setProtectedHeader({alg:'ES256'}).setSubject(sub)
     .setAudience('authenticated').setIssuer(iss).setExpirationTime(exp).sign(privateKey)
 }
 tokens.nonAdmin=await signed(outsider,'aal2')
 tokens.adminNoMfa=await signed(adminId,'aal1')
 tokens.admin=await signed(adminId,'aal2')
 let calls=0
 const database={async call(p){
   calls++
   return (await db.query('select public.relay_access_control($1,$2,$3,$4,$5,$6) r',
     [p.op,p.body,p.digest_hex,p.admin_id,p.aal,p.trusted_ip])).rows[0].r
 },async transfer(p){
   calls++
   return (await db.query('select public.relay_transfer($1,$2,$3,$4) r',[p.op,p.body,p.digest_hex,p.trusted_ip])).rows[0].r
 }}
 const deps={database,adminOrigin:'https://panel.invalid',verifyAdmin:adminVerifier(publicKey,issuer)}
 const handler=createHandler(deps)
 function req(path,token,body,headers={},method='POST'){
   const h={'Content-Type':'application/json',...headers}
   if(token!==null)h.Authorization='Bearer '+token
   return new Request('https://local.invalid'+path,{method,headers:h,body:body===undefined?undefined:typeof body==='string'?body:JSON.stringify(body)})
 }
 for(const [path,payload] of routes){
   await t.test(path,async()=>{
     for(const [actor,token] of Object.entries(tokens)){
       const health=path==='/health'
       const device=!path.includes('/admin/')
       const wrong=path.endsWith('/confirm') && actor==='sender'
       const expected=health?200:path.endsWith('/enroll')?403:wrong?403:device?(['sender','receiver','otherPeer'].includes(actor)?200:401)
         :actor==='admin'?(path.endsWith('/approve-route')?403:200):['nonAdmin','adminNoMfa'].includes(actor)?403:401
       const before=calls
       const response=await handler(req(path,token,health?undefined:payload,{},health?'GET':'POST'))
       assert.equal(response.status,expected,actor)
       if(health)assert.equal(calls,before)
       assert.equal(response.headers.get('cache-control'),'no-store')
       if(expected!==200)assert.deepEqual(await response.json(),generic)
     }
   })
 }
 await t.test('canonical device authentication, schema, encoding and size',async()=>{
   const path='/v2/mailbox/control-ack'
   const base=tokens.sender
   const noncanonical=base.slice(0,-1)+'F'
   assert.equal(Buffer.from(noncanonical,'base64url').toString('hex'),Buffer.from(base,'base64url').toString('hex'))
   for(const token of [noncanonical,base+'=',base.slice(1),'f'.repeat(64)])assert.equal((await handler(req(path,token,{ids:[]}))).status,401)
   for(const ids of [[],[id(1)],Array(50).fill(id(1))])assert.equal((await handler(req(path,base,{ids}))).status,200)
   for(const body of [{ids:Array(51).fill(id(1))},{ids:['A'.repeat(32)]},{ids:['a'.repeat(31)]},{ids:['b'.repeat(33)]},{ids:[],x:1},{}])assert.equal((await handler(req(path,base,body))).status,400)
   const valid='{"ids":[]}'
   for(const [len,status] of [[4096,200],[4097,413]])assert.equal((await handler(req(path,base,valid.padEnd(len,' ')))).status,status)
   const malformed=req(path,base,'{}')
   const invalid=new Request(malformed.url,{method:'POST',headers:malformed.headers,body:Uint8Array.of(0xff)})
   assert.equal((await handler(invalid)).status,400)
   assert.equal((await handler(req(path,base,valid,{'Content-Type':'text/plain'}))).status,415)
   assert.equal((await handler(req(path+'?q=1',base,valid))).status,400)
 })
 await t.test('JWT audience boundary, issuer, expiry, exact origin and dependency failure',async()=>{
   const path='/v2/admin/registry'
   const audience=await new SignJWT({aal:'aal2',role:'authenticated'}).setProtectedHeader({alg:'ES256'}).setSubject(adminId).setAudience('other').setIssuer(issuer).setExpirationTime('5m').sign(privateKey)
   for(const token of [audience,await signed(adminId,'aal2','https://other.invalid'),await signed(adminId,'aal2',issuer,1)])assert.equal((await handler(req(path,token,{}))).status,401)
   assert.equal((await handler(req(path,tokens.admin,{},{Origin:'https://panel.invalid.evil.invalid'}))).status,403)
   const preflight=await handler(req(path,null,undefined,{Origin:'https://panel.invalid'},'OPTIONS'))
   assert.equal(preflight.status,204);assert.equal(preflight.headers.get('access-control-allow-origin'),'https://panel.invalid')
   const healthOk=await handler(req('/health',null,undefined,{Origin:'https://panel.invalid'},'GET'))
   assert.equal(healthOk.status,200);assert.equal(healthOk.headers.get('access-control-allow-origin'),'https://panel.invalid')
   const healthBadOrigin=await handler(req('/health',null,undefined,{Origin:'https://evil.invalid'},'GET'))
   assert.equal(healthBadOrigin.status,403)
   const failed=createHandler({...deps,database:{call(){throw Error('synthetic private diagnostic')}}})
   const response=await failed(req(path,tokens.admin,{}))
   assert.equal(response.status,503);assert.deepEqual(await response.json(),generic)
 })
 await t.test('sensitive inputs and database diagnostics stay out of handler logs and error bodies',async()=>{
   const captured=[]
   const methods=['log','info','debug','warn','error','trace']
   const originals=new Map(methods.map(k=>[k,console[k]]))
   const marker='SYNTHETIC_BLOB_MARKER'
   const bearer=tokens.receiver
   const logCapture=(...args)=>captured.push(args.map(String).join(' '))
   try{
     for(const k of methods)console[k]=logCapture
     const failure=createHandler({...deps,database:{call:async()=>{throw Error(marker+bearer)}}})
     const leak=createHandler({...deps,database:{call:async()=>({status:200,body:{ok:true,unexpected:marker+bearer}})}})
     for(const fn of [failure,leak]){
       const res=await fn(req('/v2/mailbox/control-ack',bearer,{ids:[]}))
       assert.equal(res.status,503)
       assert.deepEqual(await res.json(),generic)
     }
     const res=await handler(req('/v2/mailbox/send',bearer,{blob:marker}))
     assert.equal(res.status,400)
     assert.deepEqual(await res.json(),generic)
   }finally{for(const [k,v] of originals)console[k]=v}
   assert.deepEqual(captured,[])
 })

 await t.test('enrollment through bilateral approval, scoped listing and revocation',async()=>{
   const post=async(path,token,body,status=200)=>{
     const res=await handler(req('/v2/'+path,token,body))
     assert.equal(res.status,status,path)
     return res.json()
   }
   const manage=(op,body,status)=>post('admin/'+op,tokens.admin,body,status)
   async function enroll(role){
     const {invite}=await manage('create-invite',{role,label:'new '+role})
     assert.match(invite,/^[0-9a-f]{64}$/)
     const raw=crypto.getRandomValues(new Uint8Array(32))
     const input={invite,credential_hash:createHash('sha256').update(raw).digest('hex')}
     await post('enroll',null,{...input,role},400)
     const result=await post('enroll',null,input)
     assert.deepEqual(Object.keys(result),['id'])
     assert.match(result.id,/^[0-9a-f]{32}$/)
     await post('enroll',null,input,403)
     return {id:result.id,token:Buffer.from(raw).toString('base64url')}
   }
   const s=await enroll('sender'),r=await enroll('receiver')
   const pair={sender:s.id,receiver:r.id}, A=id(100), B=id(101), N='ef'.repeat(32)
   const confirm={peer_id:r.id,nonce_hash:N,self_fp:A,peer_fp:B}
   const reply={peer_id:s.id,nonce_hash:N,self_fp:B,peer_fp:A}
   const approval={...pair,nonce_hash:N,sender_fp:A,receiver_fp:B}
   const registry=await manage('registry',{})
   assert.deepEqual(registry.installations.filter(x=>[s.id,r.id].includes(x.id)).map(x=>[x.label,x.role]).sort(),
     [['new receiver','receiver'],['new sender','sender']])
   for(const mismatch of [{peer_fp:B},{nonce_hash:'11'.repeat(32)}]){
     await post('pair/confirm',s.token,confirm)
     await manage('approve-route',approval,403)
     await post('pair/confirm',r.token,{...reply,...mismatch})
     await manage('approve-route',approval,403)
     await manage('unpair',pair)
   }
   await post('pair/confirm',s.token,confirm)
   await post('pair/confirm',r.token,reply)
   assert.equal((await manage('registry',{})).routes.find(x=>x.sender===s.id).active,false)
   await manage('approve-route',{...approval,receiver_fp:A},403)
   await manage('approve-route',approval)
   await manage('approve-route',approval)
   await post('pair/confirm',s.token,{...confirm,self_fp:B},403)
   for(const token of ['synthetic-old','synthetic-new'])await post('push-token',r.token,{token})
   assert.deepEqual((await db.query('select token from relay_private.push_tokens where owner_id=$1',[r.id])).rows,[{token:'synthetic-new'}])
   const live=id(51)
   for(const [row,src,dst,age] of [[live,s,r,0],[id(52),s,r,3601],[id(53),r,s,0]]){
     await db.query("insert into relay_private.mailbox values($1,$2,$3,'msg',decode('02'||repeat('00',217),'hex'),$1,statement_timestamp()-$4::int*interval '1 second')",[row,src.id,dst.id,age])
   }
   await post('mailbox/ack',tokens.otherPeer,{id:live})
   assert.deepEqual((await post('mailbox/list',r.token,{})).blobs,[{id:live,from:s.id,kind:'msg'}])
   assert.deepEqual((await post('mailbox/list',s.token,{})).blobs,[])
   assert.deepEqual((await post('mailbox/list',tokens.otherPeer,{})).blobs,[])
   for(let i=0;i<2;i++)await post('mailbox/ack',r.token,{id:live})
   assert.deepEqual((await post('mailbox/list',r.token,{})).blobs,[])
   await db.query("update relay_private.controls set issued_at=statement_timestamp()-interval '24 hours'")
   await manage('close-window',pair)
   const notices=(await post('mailbox/list',r.token,{})).control
   assert.equal(notices.length,1)
   assert.deepEqual(Object.keys(notices[0]).sort(),['id','issued_at_ms','peer','type'])
   assert.equal(notices[0].type,'close')
   await post('mailbox/control-ack',r.token,{ids:[notices[0].id]})
   await manage('revoke-installation',{id:r.id})
   await post('mailbox/list',r.token,{},401)
   assert((await post('mailbox/list',s.token,{})).control.some(x=>x.type==='peer_revoked' && x.peer===r.id))
   assert.deepEqual((await db.query('select token from relay_private.push_tokens where owner_id=$1',[r.id])).rows,[])
   const {invite}=await manage('create-invite',{role:'sender',label:'expiry',ttl_minutes:1})
   await db.query("update relay_private.invites set expires_at=statement_timestamp()-interval '1 second'")
   await post('enroll',null,{invite,credential_hash:'ad'.repeat(32)},403)
 })

 await t.test('create-invite supports 0 (non-expiring), 1..525600, default 10080 and rejects out-of-range ttl_minutes',async()=>{
   const post=async(path,token,body,status=200)=>{
     const res=await handler(req('/v2/'+path,token,body))
     assert.equal(res.status,status,path)
     return res.json()
   }
   const manage=(op,body,status)=>post('admin/'+op,tokens.admin,body,status)
   const inviteRow=async(inviteHex)=>{
     const digest=createHash('sha256').update(Buffer.from(inviteHex,'hex')).digest()
     return (await db.query('select expires_at from relay_private.invites where digest=$1',[digest])).rows[0]
   }

   // Non-expiring invite (ttl_minutes = 0) -> 9999-12-31T23:59:59Z, survives cleanup, usable once on enroll.
   const perm=await manage('create-invite',{role:'sender',label:'forever-invite',ttl_minutes:0})
   const permRow=await inviteRow(perm.invite)
   assert.equal(new Date(permRow.expires_at).toISOString(),'9999-12-31T23:59:59.000Z')
   await db.query('select relay_private.cleanup()')
   assert.ok(await inviteRow(perm.invite),'ttl_minutes=0 invite must survive relay_private.cleanup()')
   const permRaw=crypto.getRandomValues(new Uint8Array(32))
   const permCred=createHash('sha256').update(permRaw).digest('hex')
   const enrolled=await post('enroll',null,{invite:perm.invite,credential_hash:permCred})
   assert.match(enrolled.id,/^[0-9a-f]{32}$/)
   await post('enroll',null,{invite:perm.invite,credential_hash:permCred},403)

   // Max finite TTL (525600 minutes = 1 year) and default TTL (10080 minutes = 7 days).
   const beforeMax=Date.now()
   const maxInv=await manage('create-invite',{role:'receiver',label:'year-invite',ttl_minutes:525600})
   const maxRow=await inviteRow(maxInv.invite)
   const maxDiff=new Date(maxRow.expires_at).getTime()-beforeMax
   assert(maxDiff>=525599*60_000 && maxDiff<=525601*60_000,`expected ~525600m TTL, got ${maxDiff}ms`)

   const beforeDef=Date.now()
   const defInv=await manage('create-invite',{role:'sender',label:'default-invite'})
   const defRow=await inviteRow(defInv.invite)
   const defDiff=new Date(defRow.expires_at).getTime()-beforeDef
   assert(defDiff>=10079*60_000 && defDiff<=10081*60_000,`expected ~10080m default TTL, got ${defDiff}ms`)

   // Out-of-range and non-integer TTLs rejected at Edge schema and SQL RPC.
   for(const bad of [-1,525601,1.5,'0',null]){
     await manage('create-invite',{role:'sender',label:'bad-ttl',ttl_minutes:bad},400)
   }
   for(const badSql of [-1,525601]){
     const sqlRes=await database.call({op:'create-invite',body:{invite_hash:'11'.repeat(32),role:'sender',label:'bad-sql',ttl_minutes:badSql},admin_id:adminId,aal:'aal2',digest_hex:null,trusted_ip:null})
     assert.equal(sqlRes.status,400)
   }
 })

 await t.test('/v2/admin/registry returns fcm_configured and per-installation has_push_token without exposing tokens',async()=>{
   await db.query('delete from relay_private.push_tokens')
   await db.query('insert into relay_private.push_tokens values ($1,$2)',[id(2),'wake-token-secret-2'])

   const noWakerHandler=createHandler({...deps,waker:null})
   const resNoWaker=await noWakerHandler(req('/v2/admin/registry',tokens.admin,{}))
   assert.equal(resNoWaker.status,200)
   const bodyNoWaker=await resNoWaker.json()
   assert.equal(bodyNoWaker.fcm_configured,false)
   assert.equal(JSON.stringify(bodyNoWaker).includes('wake-token-'),false)
   const recNoWaker=bodyNoWaker.installations.find(x=>x.id===id(2))
   const sndNoWaker=bodyNoWaker.installations.find(x=>x.id===id(1))
   assert.equal(recNoWaker.has_push_token,true)
   assert.equal(sndNoWaker.has_push_token,false)
   assert.deepEqual(Object.keys(recNoWaker).sort(),['has_push_token','id','label','revoked','role'])

   const withWakerHandler=createHandler({...deps,waker:{async wake(){return {unregister:false}}}})
   const resWithWaker=await withWakerHandler(req('/v2/admin/registry',tokens.admin,{}))
   assert.equal(resWithWaker.status,200)
   const bodyWithWaker=await resWithWaker.json()
   assert.equal(bodyWithWaker.fcm_configured,true)
   assert.equal(bodyWithWaker.installations.find(x=>x.id===id(2)).has_push_token,true)
   assert.equal(bodyWithWaker.installations.find(x=>x.id===id(1)).has_push_token,false)
   assert.equal(JSON.stringify(bodyWithWaker).includes('wake-token-'),false)

   // Dropping the stale token updates has_push_token back to false.
   await db.query("select public.relay_drop_push_token('wake-token-secret-2')")
   const resDropped=await withWakerHandler(req('/v2/admin/registry',tokens.admin,{}))
   const bodyDropped=await resDropped.json()
   assert.equal(bodyDropped.installations.find(x=>x.id===id(2)).has_push_token,false)

   // Unexpected token field leaked by database is blocked by strict response schema (503).
   const leakyDb=createHandler({
     ...deps,
     waker:{async wake(){return {unregister:false}}},
     database:{call:async()=>({status:200,body:{routes:[],installations:[{id:id(1),role:'sender',label:'s',revoked:false,has_push_token:true,token:'wake-token-leak'}]}})},
   })
   const leakyRes=await leakyDb(req('/v2/admin/registry',tokens.admin,{}))
   assert.equal(leakyRes.status,503)
   assert.deepEqual(await leakyRes.json(),generic)
 })

})
