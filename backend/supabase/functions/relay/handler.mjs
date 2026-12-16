import { z } from 'zod'
import { jwtVerify } from 'jose'
import { Buffer } from 'node:buffer'

const id=z.string().regex(/^[0-9a-f]{32}$/).length(32)
const empty=z.strictObject({})
const pair=z.strictObject({sender:id,receiver:id})
const hash=z.string().length(64).regex(/^[0-9a-f]+$/)
const role=z.enum(['sender','receiver'])
const label=z.string().refine(s=>[...s].length>=1 && [...s].length<=32 && !/[\p{Cc}\p{Cs}]/u.test(s))
const blobHex=z.string().regex(/^(?:[0-9a-f]{2})+$/)
// msg blob: 218..8474 bytes. window and ack blobs: exactly 187 bytes. Hex doubles the length.
const sendBody=z.strictObject({to:id,kind:z.enum(['msg','window','ack']),client_msg_id:id,blob:blobHex})
 .refine(b=>b.kind==='msg'?(b.blob.length>=436 && b.blob.length<=16948):b.blob.length===374)
 .refine(b=>b.blob.startsWith('02'))
const confirmation=z.strictObject({nonce_hash:hash,self_fp:id,peer_fp:id})
const endpoints=new Map([
 ['/v2/admin/create-invite',['create-invite',z.strictObject({role,label,ttl_minutes:z.number().int().refine(n=>n===0 || (n>=1 && n<=525600)).default(10080)})]],
 ['/v2/enroll',['enroll',z.strictObject({invite:hash,credential_hash:hash})]],
 ['/v2/push-token',['push-token',z.strictObject({token:z.string().min(1).max(2048).regex(/^[!-~]+$/)})]],
 ['/v2/pair/confirm',['pair-confirm',confirmation.extend({peer_id:id})]],
 ['/v2/admin/approve-route',['approve-route',pair.extend({nonce_hash:hash,sender_fp:id,receiver_fp:id})]],
 ['/v2/mailbox/send',['send',sendBody]],
 ['/v2/mailbox/fetch',['fetch',z.strictObject({id})]],
 ['/v2/mailbox/list',['list',empty]],
 ['/v2/mailbox/ack',['ack',z.strictObject({id})]],
 ['/v2/mailbox/control-ack',['control-ack',z.strictObject({ids:z.array(id).max(50)})]],
 ['/v2/admin/registry',['registry',empty]],
 ['/v2/admin/audit-list',['audit-list',empty]],
 ['/v2/admin/close-window',['close-window',pair]],
 ['/v2/admin/unpair',['unpair',pair]],
 ['/v2/admin/revoke-installation',['revoke-installation',z.strictObject({id})]]
])
const transferOps=new Set(['send','fetch'])
const bodyLimit=path=>path==='/v2/mailbox/send'?17500:4096
const genericError={error:'request_failed'}
const uuid=z.string().uuid()
const okResponse=z.strictObject({ok:z.literal(true)})
const registryResponse=z.strictObject({
 fcm_configured:z.boolean(),
 routes:z.array(pair.extend({
  active:z.boolean(),sender_confirmation:confirmation.nullable(),receiver_confirmation:confirmation.nullable()
 })),
 installations:z.array(z.strictObject({
  id, role:z.enum(['sender','receiver']),label:z.string(),revoked:z.boolean(),has_push_token:z.boolean()
 }))
})
const auditResponse=z.strictObject({entries:z.array(z.strictObject({
 action:z.enum(['close-window','unpair','revoke-installation','create-invite','approve-route']),at_ms:z.number().int().nonnegative()
})).max(100)})
const listResponse=z.strictObject({
 blobs:z.array(z.strictObject({id,from:id,kind:z.enum(['msg','window','ack'])})),
 control:z.array(z.strictObject({id,peer:id,type:z.enum(['close','peer_revoked']),issued_at_ms:z.number().int().nonnegative()}))
})
const fetchResponse=z.strictObject({id,from:id,kind:z.enum(['msg','window','ack']),blob:blobHex})
const sendResponse=z.strictObject({ok:z.literal(true),wake:z.string().min(1).max(2048).nullable()})
const readSchemas=new Map([['fetch',fetchResponse],['send',sendResponse],['list',listResponse],['enroll',z.strictObject({id})],['registry',registryResponse],['audit-list',auditResponse]])
export function adminVerifier(key,issuer){
 return async token=>{
   const {payload}=await jwtVerify(token,key,{algorithms:['ES256','RS256'],issuer,
     audience:'authenticated',requiredClaims:['exp','sub','aal']})
   if(!uuid.safeParse(payload.sub).success || payload.role!=='authenticated')throw Error('invalid identity')
   return {id:payload.sub,aal:payload.aal}
 }
}

async function digestBearer(token){
 if(!/^[A-Za-z0-9_-]{43}$/.test(token) || token.length!==43)return null
 const raw=Buffer.from(token,'base64url')
 if(raw.length!==32 || raw.toString('base64url')!==token)return null
 return Buffer.from(await crypto.subtle.digest('SHA-256',raw)).toString('hex')
}
async function boundedBody(req,limit=4096){
 // Count raw bytes while streaming. Content-Length is optional and untrusted.
 const reader=req.body?.getReader()
 if(!reader)return {status:400}
 const chunks=[]
 let size=0
 try{
   for(;;){
     const {done,value}=await reader.read()
     if(done)break
     size+=value.length
     if(size>limit){await reader.cancel();return {status:413}}
     chunks.push(value)
   }
   const source=new TextDecoder('utf-8',{fatal:true}).decode(Buffer.concat(chunks,size))
   return {body:JSON.parse(source)}
 }catch{return {status:400}}
 finally{reader.releaseLock()}
}

export function isPermanentFcmTokenRejection(status, body){
 if(status!==400 && status!==403 && status!==404)return false
 const err=body && typeof body==='object'?body.error:null
 const errStatus=err && typeof err==='object'?err.status:null
 const details=err && typeof err==='object' && Array.isArray(err.details)?err.details:[]
 const hasCode=code=>details.some(d=>d && typeof d==='object' && d.errorCode===code)
 if(status===404)return hasCode('UNREGISTERED')
 if(status===403)return hasCode('SENDER_ID_MISMATCH')
 if(status===400 && errStatus==='INVALID_ARGUMENT'){
  return details.some(d=>{
   if(!d || typeof d!=='object' || !Array.isArray(d.fieldViolations))return false
   const t=d['@type']
   if(t!==undefined && !String(t).includes('BadRequest'))return false
   return d.fieldViolations.some(v=>v && typeof v==='object' && v.field==='message.token')
  })
 }
 return false
}

export function fcmErrorCodeOnly(status, body){
 const err=body && typeof body==='object'?body.error:null
 const details=err && typeof err==='object' && Array.isArray(err.details)?err.details:[]
 const detailCode=details.find(d=>d && typeof d==='object' && typeof d.errorCode==='string' && /^[A-Z0-9_]{1,40}$/.test(d.errorCode))?.errorCode
 const statusText=err && typeof err==='object' && typeof err.status==='string' && /^[A-Z0-9_]{1,40}$/.test(err.status)?err.status:null
 const codeNum=Number.isInteger(status)?status:0
 const suffix=detailCode ?? statusText
 return suffix?`${codeNum}:${suffix}`:`HTTP_${codeNum}`
}

export function createHandler({database,verifyAdmin,adminOrigin,mount='',waker=null,onFcmKeptError=null,fcmConfigured=Boolean(waker)}){
 const fcmKeptErrors=new Map()
 async function handle(req){
   const headers={'Cache-Control':'no-store','X-Content-Type-Options':'nosniff','Content-Type':'application/json','Vary':'Origin'}
   const reply=(status,body=genericError)=>new Response(status===204?null:JSON.stringify(body),{status,headers})
   try{
     const url=new URL(req.url)
     if(url.search)return reply(400)
     if(mount && !url.pathname.startsWith(mount+'/'))return reply(404)
     const path=url.pathname.slice(mount.length)
     const origin=req.headers.get('origin')
     if(path==='/health'){
       if(origin!==null){
         if(!adminOrigin || origin!==adminOrigin)return reply(403)
         headers['Access-Control-Allow-Origin']=origin
       }
       if(req.method==='OPTIONS' && origin){
         headers['Access-Control-Allow-Methods']='GET'
         headers['Access-Control-Allow-Headers']='Content-Type'
         return reply(204)
       }
       return req.method==='GET'?reply(200,{ok:true}):reply(405)
     }
     const endpoint=endpoints.get(path)
     if(!endpoint)return reply(404)
     const [op,schema]=endpoint
     const admin=path.startsWith('/v2/admin/')
     if(origin!==null){
       if(!admin || !adminOrigin || origin!==adminOrigin)return reply(403)
       headers['Access-Control-Allow-Origin']=origin
     }
     if(req.method==='OPTIONS' && admin && origin){
       headers['Access-Control-Allow-Methods']='POST'
       headers['Access-Control-Allow-Headers']='Authorization, Content-Type'
       return reply(204)
     }
     if(req.method!=='POST')return reply(405)
     if(req.headers.get('content-type')?.split(';')[0].trim().toLowerCase()!=='application/json')return reply(415)
     const auth=req.headers.get('authorization')??''
     if(op!=='enroll' && (!auth.startsWith('Bearer ') || auth.length>8192))return reply(401)
     const token=auth.slice(7)
     let admin_id=null,aal=null,digest_hex=null
     if(admin){
       let claims
       try{claims=await verifyAdmin(token)}catch{return reply(401)}
       if(claims.aal!=='aal2')return reply(403)
       admin_id=claims.id
       aal=claims.aal
     }else if(op!=='enroll'){
       digest_hex=await digestBearer(token)
       if(digest_hex===null)return reply(401)
     }
     const decoded=await boundedBody(req,bodyLimit(path))
     if(decoded.status)return reply(decoded.status)
     const parsed=schema.safeParse(decoded.body)
     if(!parsed.success)return reply(400)
     let body=parsed.data
     let oneTimeInvite
     if(op==='create-invite' || op==='enroll'){
       const raw=op==='enroll'?Buffer.from(body.invite,'hex'):crypto.getRandomValues(new Uint8Array(32))
       const invite_hash=Buffer.from(await crypto.subtle.digest('SHA-256',raw)).toString('hex')
       if(op==='create-invite'){
         oneTimeInvite=Buffer.from(raw).toString('hex')
         body={...body,invite_hash}
       }else{
         body={invite_hash,credential_hash:body.credential_hash}
       }
     }
     const result=transferOps.has(op)
       ?await database.transfer({op,body,digest_hex,trusted_ip:null})
       :await database.call({op,body,admin_id,aal,digest_hex,trusted_ip:null})
     if(result?.status===200){
       const rawOutput=op==='registry' && result.body && typeof result.body==='object' && !Array.isArray(result.body)
         ? {...result.body,fcm_configured:Boolean(fcmConfigured)}
         : result.body
       const output=(readSchemas.get(op)??okResponse).safeParse(rawOutput)
       if(!output.success)return reply(503)
       if(op==='send'){
         // The wake token never reaches the caller. A failed or slow wake never fails the send:
         // the blob is already queued and the receiver also syncs when it next opens.
         if(output.data.wake && waker){
           try{
             await Promise.race([
               Promise.resolve(waker.wake(output.data.wake)).then(async wakeOutcome=>{
                 if(wakeOutcome?.unregister===true && typeof database.dropPushToken==='function'){
                   await database.dropPushToken(output.data.wake)
                 }else if(wakeOutcome && wakeOutcome.unregister===false && typeof wakeOutcome.errorCode==='string'){
                   const code=fcmErrorCodeOnly(0,{error:{status:wakeOutcome.errorCode.replace(/^\d+:/,'')}})
                   const key=/^[0-9]{3}:[A-Z0-9_]{1,40}$/.test(wakeOutcome.errorCode) || /^HTTP_\d{1,3}$/.test(wakeOutcome.errorCode)
                     ? wakeOutcome.errorCode : code
                   fcmKeptErrors.set(key,(fcmKeptErrors.get(key) ?? 0)+1)
                   console.warn('fcm_wake_error',key)
                   if(typeof onFcmKeptError==='function')onFcmKeptError(key)
                 }
               }),
               new Promise(r=>setTimeout(r,2000)),
             ])
           }catch{}
         }
         return reply(200,{ok:true})
       }
       return reply(200,op==='create-invite'?{invite:oneTimeInvite}:output.data)
     }
     return reply([400,401,403,404,429].includes(result?.status)?result.status:503)
   }catch{return reply(503)}
 }
 handle.fcmKeptErrorCounts=()=>({
  total: [...fcmKeptErrors.values()].reduce((a,b)=>a+b,0),
  byCode: Object.fromEntries(fcmKeptErrors.entries()),
 })
 return handle
}
