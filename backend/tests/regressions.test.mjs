import test from 'node:test'
import assert from 'node:assert/strict'
import {access,readFile} from 'node:fs/promises'
import {createHash,randomBytes} from 'node:crypto'
import {PGlite} from '@electric-sql/pglite'
import {pgcrypto} from '@electric-sql/pglite/contrib/pgcrypto'
import {createHandler} from '../supabase/functions/relay/handler.mjs'

const root=new URL('../../',import.meta.url)
const file=p=>new URL(p,root)
test('F1: ten thousand synthetic credential misses leave device and emergency admin budgets available',async t=>{
 const db=new PGlite({extensions:{pgcrypto}})
 t.after(()=>db.close())
 await db.exec('create role anon;create role authenticated;create role service_role;')
 await db.exec(await readFile(file('backend/supabase/migrations/202612070001_controls.sql'),'utf8'))
 const admin='00000000-0000-4000-8000-000000000001'
 const raw=randomBytes(32), device='12'.repeat(16)
 const valid=createHash('sha256').update(raw).digest('hex')
 await db.query("insert into relay_private.installations values ($1,'sender','demo',decode($2,'hex'),false)",[device,valid])
 await db.query('insert into relay_private.admins values ($1)',[admin])
 const handler=createHandler({
   database:{call:async p=>(await db.query('select public.relay_access_control($1,$2,$3,$4,$5,$6) result',
     [p.op,p.body,p.digest_hex,p.admin_id,p.aal,p.trusted_ip])).rows[0].result},
   verifyAdmin:async token=>{assert.equal(token,'local-admin');return {id:admin,aal:'aal2'}}
 })
 const call=async(path,token,body)=>{
   const request=new Request('https://fixture.invalid/v2/'+path,{method:'POST',headers:{
     'content-type':'application/json',authorization:'Bearer '+token},body:JSON.stringify(body)})
   return (await handler(request)).status
 }
 // In-process Web Requests only; no network or external target.
 for(let i=0;i<10000;i++){
   const result=await call('mailbox/control-ack',randomBytes(32).toString('base64url'),{ids:[]})
   assert([401,429].includes(result))
 }
 const outcomes=[await call('mailbox/control-ack',raw.toString('base64url'),{ids:[]}),
   await call('admin/revoke-installation','local-admin',{id:device})]
 assert.deepEqual(outcomes,[200,200])
 assert.equal((await db.query('select revoked from relay_private.installations')).rows[0].revoked,true)
 const scopes=(await db.query('select distinct scope from relay_private.budgets')).rows.map(x=>x.scope)
 assert(scopes.includes('authfail:global'))
 assert(scopes.every(x=>/^(authfail|admin|device):/.test(x)))
})
test('F2: deployment does not require destructive retirement work',async()=>{
 for(const name of ['backend/supabase/migrations/202612070000_retire.sql','backend/tests/retire.test.mjs'])await assert.rejects(access(file(name)),{code:'ENOENT'})
 const doc=await readFile(file('docs/operations/deploying.md'),'utf8')
 assert.match(doc,/projects that you own or administer/i)
 assert.doesNotMatch(doc,/delete (?:the|any) old Supabase or Firebase projects/i)
})
test('F3: streamed body limit is 17500 on send and 4096 on ordinary endpoints',async()=>{
 const handler=createHandler({database:{call:async()=>({status:200,body:{ok:true}})}})
 for(const [path,size,body] of [['/v2/mailbox/send',17500,'{}'],['/v2/mailbox/control-ack',4096,'{"ids":[]}']]){
  for(const extra of [0,1]){
   const req=new Request('https://fixture.invalid'+path,{method:'POST',headers:{authorization:'Bearer '+'A'.repeat(43),'content-type':'application/json'},body:body.padEnd(size+extra,' ')})
   const res=await handler(req)
   if(extra)assert.equal(res.status,413)
   else assert.equal(res.status,path.endsWith('send')?400:200)
  }
 }
})
test('F4: deployment prerequisites include asymmetric JWKS, short sessions and staging verification scope',async()=>{
 const doc=await readFile(file('docs/operations/deploying.md'),'utf8')
 assert.match(doc,/asymmetric signing key/i)
 assert.match(doc,/\.well-known\/jwks\.json/)
 assert.match(doc,/short admin session/i)
 assert.match(doc,/run it there before relying on a new deployment/i)
})
