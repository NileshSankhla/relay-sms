import test from 'node:test'
import assert from 'node:assert/strict'
import {execFileSync,spawn,spawnSync} from 'node:child_process'
import {mkdtempSync,readFileSync,rmSync} from 'node:fs'
import {tmpdir} from 'node:os'
import {join} from 'node:path'
import {setTimeout as delay} from 'node:timers/promises'

// Creates its own short-lived cluster with only a private Unix socket.
// Deliberately accepts no connection string or existing server.
const bin=name=>process.env.PG_BIN?join(process.env.PG_BIN,name):name
const available=['initdb','pg_ctl','psql'].every(n=>spawnSync(bin(n),['--version']).status===0)
test('native PostgreSQL: two sessions concurrently acknowledge the same blob',{
 skip:available?false:'NOT VERIFIED: native initdb, pg_ctl and psql required',timeout:30000
},async()=>{
 const tmp=mkdtempSync(join(tmpdir(),'relay-race-'))
 const data=join(tmp,'pg')
 const args=['-X','-qAt','-v','ON_ERROR_STOP=1','-h',tmp,'-p','55432','-U','relay_test','-d','postgres']
 const run=(sql)=>execFileSync(bin('psql'),args,{input:sql,encoding:'utf8',timeout:5000}).trim()
 const children=[]
 let started=false
 function session(sql){
   const proc=spawn(bin('psql'),args,{stdio:['pipe','pipe','pipe']})
   children.push(proc)
   let output=''
   proc.stdout.on('data',chunk=>{output+=chunk})
   const done=new Promise(resolve=>proc.once('close',code=>resolve(code)))
   proc.stdin.write(sql+'\n')
   return {proc,output:()=>output,done}
 }
 async function until(predicate){
   const deadline=Date.now()+5000
   while(!predicate()){
     if(Date.now()>=deadline)throw Error('session synchronization timed out')
     await delay(25)
   }
 }
 try{
   execFileSync(bin('initdb'),['-D',data,'-U','relay_test','--no-locale','--auth=trust'],{stdio:'ignore'})
   execFileSync(bin('pg_ctl'),['-D',data,'-l',join(tmp,'pg.log'),'-o',"-k "+tmp+" -p 55432 -c listen_addresses=''","-w","start"],{stdio:'ignore'})
   started=true
   run('create role anon;create role authenticated;create role service_role;')
   run(readFileSync(new URL('../backend/supabase/migrations/202612070001_controls.sql',import.meta.url),'utf8'))
   run("insert into relay_private.installations values(repeat('1',32),'sender','S',decode(repeat('aa',32),'hex'),false),(repeat('2',32),'receiver','R',decode(repeat('bb',32),'hex'),false);insert into relay_private.mailbox values(repeat('3',32),repeat('1',32),repeat('2',32),'msg',decode('02'||repeat('00',217),'hex'),repeat('4',32),now());")
   const ack="select public.relay_access_control('ack',jsonb_build_object('id',repeat('3',32)),repeat('bb',32))->>'status';"
   const first=session('begin;'+ack+"select 'first_done';")
   await until(()=>first.output().includes('first_done'))
   const second=session("set application_name='relay_second_ack';"+ack)
   second.proc.stdin.end()
   await until(()=>run("select exists(select from pg_stat_activity where application_name='relay_second_ack' and wait_event_type='Lock')")==='t')
   first.proc.stdin.end('commit;\n')
   assert.deepEqual(await Promise.all([first.done,second.done]),[0,0])
   assert.match(first.output(),/^200$/m)
   assert.equal(second.output().trim(),'200')
   assert.equal(run('select count(*) from relay_private.mailbox'),'0')
 }finally{
   for(const child of children)if(child.exitCode===null)child.kill()
   if(started)execFileSync(bin('pg_ctl'),['-D',data,'-m','immediate','-w','stop'],{stdio:'ignore'})
   rmSync(tmp,{recursive:true,force:true})
 }
})
