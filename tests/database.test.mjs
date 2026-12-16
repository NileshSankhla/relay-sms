import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { PGlite } from '@electric-sql/pglite'
import { pgcrypto } from '@electric-sql/pglite/contrib/pgcrypto'

const admin = '00000000-0000-4000-8000-000000000001'
const sender = '1'.repeat(32), receiver = '2'.repeat(32)
const hashS = 'ab'.repeat(32), hashR = 'cd'.repeat(32)
const tables = ['invites','confirmations','installations','admins','routes','push_tokens','mailbox','controls','audit','budgets','sent_ids']
const migrations = await Promise.all(
  ['202612070001_controls', '202612070003_transfer', '202612090001_drop_stale_push_token', '202612120001_invite_and_deploy_fixes'].map(f =>
    readFile(new URL(`../backend/supabase/migrations/${f}.sql`, import.meta.url), 'utf8')
  )
)

test('isolated SQL, PGlite single session', async t => {
 const db = new PGlite({extensions:{pgcrypto}})
 t.after(()=>db.close())
 await db.exec('create role anon; create role authenticated; create role service_role;')
 for (const sql of migrations) await db.exec(sql)
 async function rows(sql,args=[]) { return (await db.query(sql,args)).rows }
 async function rpc(op,body={},digest=null,actor=admin,aal='aal2') {
   return (await rows('select public.relay_access_control($1,$2::jsonb,$3,$4::uuid,$5) as r',
     [op,JSON.stringify(body),digest,actor,aal]))[0].r
 }
 await rows('insert into relay_private.admins values ($1)',[admin])
 for (const [id,role,hash] of [[sender,'sender',hashS],[receiver,'receiver',hashR]]) {
   await rows("insert into relay_private.installations(id,role,label,credential_hash) values ($1,$2,'demo',decode($3,'hex'))",[id,role,hash])
 }
 const count = async (t) => Number((await rows('select count(*) as n from relay_private.'+t))[0].n)
 await t.test('direct roles denied on every table and on service RPC',async ()=>{
   const actual = await rows("select relname,relrowsecurity,relforcerowsecurity from pg_class where relnamespace='relay_private'::regnamespace and relkind='r'")
   assert.deepEqual(actual.map(x=>x.relname).sort(),[...tables].sort())
   assert(actual.every(x=>x.relrowsecurity && x.relforcerowsecurity))
   for(const role of ['anon','authenticated']){
     await db.exec('set role '+role)
     for(const t of tables) for(const sql of ['select * from ','delete from ']) {
       await assert.rejects(rows(sql+'relay_private.'+t),{code:'42501'})
     }
     await assert.rejects(rpc('registry'),{code:'42501'})
     await assert.rejects(rows("select public.relay_transfer('fetch','{}'::jsonb)"),{code:'42501'})
     await assert.rejects(rows('select relay_private.cleanup()'),{code:'42501'})
     await db.exec('reset role')
   }
   await db.exec('set role service_role')
   assert.equal((await rpc('registry')).status,200)
   await db.exec('reset role')
 })
 await t.test('admin allowlist and MFA required, no claims inferred from supplied body',async()=>{
   for(const op of ['registry','audit-list','close-window','unpair','revoke-installation']){
     for(const [sub,aal] of [[null,null],[admin,'aal1'],['00000000-0000-4000-8000-000000000009','aal2']]){
       assert.equal((await rpc(op,{id:sender,sender,receiver},hashS,sub,aal)).status,403)
     }
   }
   assert.equal(await count('audit'),0)
 })
 await rows('insert into relay_private.routes values ($1,$2,true)',[sender,receiver])
 await t.test('R14 random ids, opaque ownership and idempotent acknowledgement',async()=>{
   assert.equal((await rpc('close-window',{sender,receiver})).status,200)
   const notices=await rows('select * from relay_private.controls')
   assert.equal(new Set(notices.map(x=>x.id)).size,2)
   assert(notices.every(x=>/^[a-f0-9]{32}$/.test(x.id) && x.type==='close'))
   const id=notices.find(x=>x.owner_id===receiver).id
   for(const [digest,len] of [[null,0],['00'.repeat(32),0],[hashS,51]]) {
     assert.equal((await rpc('control-ack',{ids:Array(len).fill(id)},digest,null,null)).status,len===51?400:401)
   }
   assert.equal((await rpc('control-ack',{ids:[id]},hashS)).status,200)
   assert.equal(await count('controls'),2)
   for(const ids of [Array(50).fill(id),[id],[]]) assert.deepEqual(await rpc('control-ack',{ids},hashR),{status:200,body:{ok:true}})
   assert.equal(await count('controls'),1)
 })
 async function mailbox(id,src,dst,kind,size,ageSeconds) {
   return rows("insert into relay_private.mailbox values($1,$2,$3,$4,decode('02'||repeat('00',$5::int-1),'hex'),$1,statement_timestamp()-$6::int*interval '1 second')",[id,src,dst,kind,size,ageSeconds])
 }
 await t.test('decoded blob size edges and independent TTL cleanup',async()=>{
   for(const [i,kind,max,ttl] of [[1,'msg',8474,3600],[2,'window',187,1800],[3,'ack',187,1800]]) {
     const src=kind==='window'?receiver:sender, dst=kind==='window'?sender:receiver
     await mailbox(String(i).repeat(32),src,dst,kind,max,ttl)
     await assert.rejects(mailbox('f'.repeat(32),src,dst,kind,max+1,0),{code:'23514'})
   }
   await mailbox('a'.repeat(32),sender,receiver,'msg',218,3595)
   await rows("update relay_private.controls set issued_at=statement_timestamp()-interval '24 hours'")
   await rows('select relay_private.cleanup()')
   assert.equal(await count('mailbox'),1)
   assert.equal(await count('controls'),0)
 })
 await t.test('budget rejection and storage outage leave controls intact',async()=>{
   await db.exec('truncate relay_private.budgets')
   const verdicts=await rows("select public.relay_access_control('control-ack',$1,$2)->>'status' code from generate_series(1,61)",[JSON.stringify({ids:[]}),hashR])
   assert.equal(verdicts.filter(x=>x.code==='200').length,60)
   assert.equal(verdicts[60].code,'429')
   await db.exec('alter table relay_private.budgets rename to budget_unavailable')
   try { await assert.rejects(rpc('close-window',{sender,receiver}),{code:'42P01'}) }
   finally { await db.exec('alter table relay_private.budget_unavailable rename to budgets') }
   assert.equal(await count('controls'),0)
 })
 await t.test('F1 class-specific budgets enforce exact ceilings independently',async()=>{
   await db.exec('truncate relay_private.budgets')
   for (const [op,limit] of [['registry',60],['close-window',240],['revoke-installation',240],['unpair',240]]){
     const result=await rows("select public.relay_access_control($1,'{}',null,$2,'aal2')->>'status' code from generate_series(1,$3)",[op,admin,limit+1])
     assert.equal(result.filter(x=>x.code==='200').length,limit)
     assert.equal(result.at(-1).code,'429')
   }
   const fails=await rows("select public.relay_access_control('control-ack','{}',$1,null,null,'192.0.2.1')->>'status' code from generate_series(1,121)",['00'.repeat(32)])
   assert.equal(fails.filter(x=>x.code==='401').length,120)
   assert.equal(fails.at(-1).code,'429')
   const another=await rows("select public.relay_access_control('control-ack','{}',$1,null,null,'192.0.2.2')->>'status' code",['00'.repeat(32)])
   assert.equal(another[0].code,'401')
   await db.exec('truncate relay_private.budgets')
 })
 await t.test('revocation rolls back on failure of the final audit write',async()=>{
   await rows('insert into relay_private.push_tokens values ($1,$2)',[sender,'synthetic'])
   await mailbox('b'.repeat(32),receiver,sender,'window',187,0)
   await db.exec("alter table relay_private.audit add constraint inject_failure check(action <> 'revoke-installation')")
   await assert.rejects(rpc('revoke-installation',{id:sender}),{code:'23514'})
   assert.equal((await rows('select revoked from relay_private.installations where id=$1',[sender]))[0].revoked,false)
   assert.equal(await count('push_tokens'),1)
   assert.equal(await count('mailbox'),2)
   assert.equal(await count('controls'),0)
   assert.equal((await rows('select active from relay_private.routes'))[0].active,true)
   await db.exec('alter table relay_private.audit drop constraint inject_failure')
   for(let i=0;i<2;i++) assert.equal((await rpc('revoke-installation',{id:sender})).status,200)
   assert.equal(await count('mailbox'),0)
   assert.equal(await count('push_tokens'),0)
   assert.deepEqual(await rows('select owner_id,peer,type from relay_private.controls'),[{owner_id:receiver,peer:sender,type:'peer_revoked'}])
   assert.equal((await rpc('control-ack',{ids:[]},hashS)).status,401)
   assert.equal((await rows('select active from relay_private.routes'))[0].active,false)
   assert.equal((await rows("select * from relay_private.audit where action='revoke-installation'")).length,1)
 })
 await t.test('deploy workflow allowlist SQL targets relay_private.admins (id)', async () => {
   const workflow = await readFile(new URL('../.github/workflows/deploy-instance.yml', import.meta.url), 'utf8')
   const match = workflow.match(/INSERT INTO relay_private\.admins \(([^)]+)\)/)
   assert.ok(match, 'deploy-instance.yml must insert into relay_private.admins')
   assert.equal(match[1], 'id')
   const extraAdmin = '00000000-0000-4000-8000-000000000002'
   await rows(`insert into relay_private.admins (${match[1]}) values ($1) on conflict do nothing`, [extraAdmin])
   assert.equal((await rows('select id from relay_private.admins where id=$1', [extraAdmin])).length, 1)
 })
})
