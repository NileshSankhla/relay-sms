begin;
create schema relay_private;
revoke all on schema relay_private from public,anon,authenticated;
create schema if not exists extensions;
create extension if not exists pgcrypto with schema extensions;
create domain relay_private.id as text collate "C" check (value ~ '^[0-9a-f]{32}$');
create table relay_private.installations (
 id relay_private.id primary key, role text not null check(role in ('sender','receiver')),
 label text not null check(length(label) between 1 and 32 and label !~ '[[:cntrl:]]'),
 credential_hash bytea unique check(octet_length(credential_hash)=32),
 revoked boolean not null default false, check(revoked=(credential_hash is null))
);
create table relay_private.admins (id uuid primary key);
create table relay_private.routes (
 sender relay_private.id references relay_private.installations,
 receiver relay_private.id references relay_private.installations,
 active boolean not null default false, primary key(sender,receiver), check(sender<>receiver)
);
create table relay_private.invites (
 digest bytea primary key check(octet_length(digest)=32),
 role text not null check(role in ('sender','receiver')), label text not null
   check(length(label) between 1 and 32 and label !~ '[[:cntrl:]]'),
 expires_at timestamptz not null
);
create table relay_private.confirmations (
 owner_id relay_private.id references relay_private.installations,
 peer relay_private.id references relay_private.installations,
 nonce_hash bytea not null check(octet_length(nonce_hash)=32),
 self_fp relay_private.id not null, peer_fp relay_private.id not null,
 primary key(owner_id,peer), check(owner_id<>peer)
);
create table relay_private.push_tokens (
 owner_id relay_private.id primary key references relay_private.installations, token text not null
);
-- Private retention and revocation targets. No ingestion or retrieval RPC.
create table relay_private.mailbox (
 id relay_private.id primary key,
 src relay_private.id not null references relay_private.installations,
 dst relay_private.id not null references relay_private.installations, check(src<>dst),
 kind text not null check(kind in ('msg','window','ack')), blob bytea not null,
 client_msg_id relay_private.id not null, unique(src, client_msg_id),
 created_at timestamptz not null default statement_timestamp(),
 check (get_byte(blob,0)=2 and case when kind='msg' then octet_length(blob) between 218 and 8474 else octet_length(blob)=187 end)
);
create index on relay_private.mailbox(dst);
create index on relay_private.mailbox(created_at);
create table relay_private.controls (
 id relay_private.id primary key default encode(extensions.gen_random_bytes(16),'hex'),
 owner_id relay_private.id not null references relay_private.installations,
 peer relay_private.id not null references relay_private.installations, check(owner_id<>peer),
 type text not null check(type in ('close','peer_revoked')),
 issued_at timestamptz not null default statement_timestamp()
);
create index on relay_private.controls(owner_id,id);
create index on relay_private.controls(issued_at);
create table relay_private.audit (
 event_id bigint generated always as identity primary key, actor uuid not null, action text not null,
 target relay_private.id, peer relay_private.id, created_at timestamptz not null default statement_timestamp()
);
create table relay_private.budgets (
 scope text not null, bucket bigint not null, hits integer not null, primary key(scope,bucket)
);
do $$
declare t text;
begin
 foreach t in array array['invites','confirmations','installations','admins','routes','push_tokens','mailbox','controls','audit','budgets'] loop
   execute format('alter table relay_private.%I enable row level security',t);
   execute format('alter table relay_private.%I force row level security',t);
 end loop;
 if exists(select from pg_publication where puballtables) then raise exception 'incompatible publication'; end if;
end $$;
revoke all on all tables in schema relay_private from public,anon,authenticated;
create function relay_private.consume(k text,lim integer) returns boolean
language sql security definer set search_path=pg_catalog,pg_temp as $$
 with counted as (
   insert into relay_private.budgets as b values(k,floor(extract(epoch from statement_timestamp())/60)::bigint,1)
   on conflict(scope,bucket) do update set hits=b.hits+1 where b.hits<lim returning 1
 ) select exists(select from counted)
$$;
create function relay_private.cleanup() returns void
language plpgsql security definer set search_path=pg_catalog,pg_temp as $$
begin
 delete from relay_private.invites where expires_at<=statement_timestamp();
 delete from relay_private.mailbox where created_at+
   case kind when 'msg' then interval '15 minutes' else interval '30 minutes' end<=statement_timestamp();
 delete from relay_private.controls where issued_at<=statement_timestamp()-interval '24 hours';
 delete from relay_private.budgets where bucket<floor(extract(epoch from statement_timestamp())/60)::bigint-1;
end $$;
create function public.relay_access_control(op text, body jsonb, digest_hex text default null,
 admin_id uuid default null, aal text default null, trusted_ip inet default null)
returns jsonb language plpgsql security definer set search_path=pg_catalog,pg_temp as $$
declare
 dev relay_private.installations;
 target_id text;
 s text;
 r text;
 supplied bytea;
 expected bytea;
 diff integer := 0;
 invitation relay_private.invites;
 other_device relay_private.installations;
 prior relay_private.confirmations;
 route_active boolean;
 success jsonb := '{"status":200,"body":{"ok":true}}';
begin
 if op is null or op not in ('control-ack','revoke-installation','close-window','unpair','registry','audit-list','enroll','create-invite','approve-route','push-token','pair-confirm','list','ack') then return '{"status":403}'; end if;
 if op='enroll' then
   if not relay_private.consume('enroll:global',30) then return '{"status":429}'; end if;
   if trusted_ip is not null and not relay_private.consume('enroll:ip:'||host(trusted_ip),10) then return '{"status":429}'; end if;
   select * into invitation from relay_private.invites where digest=decode(body->>'invite_hash','hex') for update;
   if invitation.digest is null or invitation.expires_at<=clock_timestamp() then return '{"status":403}'; end if;
   target_id:=encode(extensions.gen_random_bytes(16),'hex');
   insert into relay_private.installations(id,role,label,credential_hash)
     values(target_id,invitation.role,invitation.label,decode(body->>'credential_hash','hex'))
     on conflict(credential_hash) do nothing;
   if not found then return '{"status":403}'; end if;
   delete from relay_private.invites where digest=invitation.digest;
   return jsonb_build_object('status',200,'body',jsonb_build_object('id',target_id));
 end if;
 if op in ('control-ack','push-token','pair-confirm','list','ack') then
   if digest_hex is null or digest_hex !~ '^[0-9a-f]{64}$' then return '{"status":401}'; end if;
   supplied:=decode(digest_hex,'hex');
   select * into dev from relay_private.installations where credential_hash=supplied and not revoked for share;
   expected:=coalesce(dev.credential_hash,decode(repeat('00',32),'hex'));
   for i in 0..31 loop diff:=diff|(get_byte(supplied,i)#get_byte(expected,i)); end loop;
   if dev.id is null or diff<>0 then
     if not relay_private.consume('authfail:'||coalesce(host(trusted_ip),'global'),120) then return '{"status":429}'; end if;
     return '{"status":401}';
   end if;
   if not relay_private.consume('device:'||dev.id||':'||op,60) then return '{"status":429}'; end if;
   if op='push-token' then
     insert into relay_private.push_tokens(owner_id,token) values(dev.id,body->>'token')
       on conflict(owner_id) do update set token=excluded.token;
   elsif op='pair-confirm' then
     select * into other_device from relay_private.installations where id=body->>'peer_id' and not revoked for share;
     if other_device.id is null or other_device.role=dev.role then return '{"status":403}'; end if;
     s:=case dev.role when 'sender' then dev.id else other_device.id end;
     r:=case dev.role when 'receiver' then dev.id else other_device.id end;
     insert into relay_private.routes(sender,receiver) values(s,r) on conflict do nothing;
     select active into route_active from relay_private.routes where sender=s and receiver=r for update;
     select * into prior from relay_private.confirmations where owner_id=dev.id and peer=other_device.id;
     if prior.owner_id is not null then
       if (prior.nonce_hash,prior.self_fp,prior.peer_fp) =
          (decode(body->>'nonce_hash','hex'),body->>'self_fp',body->>'peer_fp') then return success; end if;
       -- Once recorded, a different transcript requires explicit unpairing.
       return '{"status":403}';
     end if;
     if route_active then return '{"status":403}'; end if;
     insert into relay_private.confirmations values
       (dev.id,other_device.id,decode(body->>'nonce_hash','hex'),body->>'self_fp',body->>'peer_fp');
   elsif op='list' then
     return jsonb_build_object('status',200,'body',jsonb_build_object(
       'blobs',(select coalesce(jsonb_agg(jsonb_build_object('id',m.id,'from',m.src,'kind',m.kind)
                  order by m.created_at,m.id),'[]')
           from relay_private.mailbox m join relay_private.routes p on p.active and
            ((m.kind in ('msg','ack') and (p.sender,p.receiver)=(m.src,m.dst)) or
             (m.kind='window' and (p.receiver,p.sender)=(m.src,m.dst)))
           join relay_private.installations source on source.id=m.src and not source.revoked
           where m.dst=dev.id and m.created_at + case m.kind when 'msg' then interval '15 minutes' else interval '30 minutes' end >statement_timestamp()),
       'control',(select coalesce(jsonb_agg(jsonb_build_object('id',id,'type',type,'peer',peer,
                   'issued_at_ms',floor(extract(epoch from issued_at)*1000)::bigint) order by issued_at,id),'[]')
           from relay_private.controls where owner_id=dev.id and issued_at>statement_timestamp()-interval '24 hours')));
   elsif op='ack' then
     delete from relay_private.mailbox where id=body->>'id' and dst=dev.id;
   else
   if jsonb_typeof(body->'ids') is distinct from 'array' then return '{"status":400}'; end if;
   if jsonb_array_length(body->'ids')>50 or exists(select from jsonb_array_elements(body->'ids') x where jsonb_typeof(x)<>'string' or (x#>>'{}') !~ '^[0-9a-f]{32}$') then return '{"status":400}'; end if;
   delete from relay_private.controls where owner_id=dev.id and id in (select jsonb_array_elements_text(body->'ids'));
   end if;
   return success;
 end if;
 if admin_id is null or aal is distinct from 'aal2' then return '{"status":403}'; end if;
 perform 1 from relay_private.admins a where a.id=admin_id for share;
 if not found then return '{"status":403}'; end if;
 if not relay_private.consume('admin:'||admin_id::text||':'||op,case when op in ('revoke-installation','close-window','unpair') then 240 else 60 end) then return '{"status":429}'; end if;
 if op='create-invite' then
   insert into relay_private.invites values(decode(body->>'invite_hash','hex'),body->>'role',body->>'label',
       statement_timestamp() + (body->>'ttl_minutes')::integer * interval '1 minute');
   insert into relay_private.audit(actor,action) values(admin_id,op);
   return success;
 end if;
 if op='registry' then
   return jsonb_build_object('status',200,'body',jsonb_build_object('installations',
    (select coalesce(jsonb_agg(jsonb_build_object('id',id,'role',role,'label',label,'revoked',revoked) order by id),'[]') from relay_private.installations),
      'routes',(select coalesce(jsonb_agg(jsonb_build_object('sender',p.sender,'receiver',p.receiver,
        'active',p.active,'sender_confirmation',case when a.owner_id is not null then jsonb_build_object(
          'nonce_hash',encode(a.nonce_hash,'hex'),'self_fp',a.self_fp,'peer_fp',a.peer_fp) end,
        'receiver_confirmation',case when b.owner_id is not null then jsonb_build_object(
          'nonce_hash',encode(b.nonce_hash,'hex'),'self_fp',b.self_fp,'peer_fp',b.peer_fp) end) order by p.sender,p.receiver),'[]')
        from relay_private.routes p left join relay_private.confirmations a on (a.owner_id,a.peer)=(p.sender,p.receiver)
        left join relay_private.confirmations b on (b.owner_id,b.peer)=(p.receiver,p.sender))));
 elsif op='audit-list' then
   return jsonb_build_object('status',200,'body',jsonb_build_object('entries',
    (select coalesce(jsonb_agg(jsonb_build_object('action',action,'at_ms',floor(extract(epoch from created_at)*1000)::bigint) order by event_id desc),'[]') from (select * from relay_private.audit order by event_id desc limit 100) q)));
 end if;
 perform pg_advisory_xact_lock(716401,2);
 if op='revoke-installation' then
   target_id:=body->>'id';
   update relay_private.installations set revoked=true, credential_hash=null where id=target_id and not revoked;
   if not found then return success; end if;
   delete from relay_private.push_tokens where owner_id=target_id;
   delete from relay_private.confirmations where owner_id=target_id or peer=target_id;
   delete from relay_private.mailbox where src=target_id or dst=target_id;
   delete from relay_private.controls where owner_id=target_id;
   insert into relay_private.controls(owner_id,peer,type)
     select distinct d.id,target_id,'peer_revoked' from relay_private.routes p join relay_private.installations d
     on d.id=case when p.sender=target_id then p.receiver else p.sender end
     where (p.sender=target_id or p.receiver=target_id) and not d.revoked;
   update relay_private.routes set active=false where sender=target_id or receiver=target_id;
   insert into relay_private.audit(actor,action,target) values(admin_id,op,target_id);
 else
   s:=body->>'sender'; r:=body->>'receiver';
   select active into route_active from relay_private.routes where sender=s and receiver=r for update;
   if op='approve-route' then
     if route_active is null or not exists (
       select from relay_private.confirmations a join relay_private.confirmations b
         on (b.owner_id,b.peer)=(a.peer,a.owner_id) and a.nonce_hash=b.nonce_hash
         and (a.self_fp,a.peer_fp)=(b.peer_fp,b.self_fp)
       join relay_private.installations ds on ds.id=a.owner_id and ds.role='sender' and not ds.revoked
       join relay_private.installations dr on dr.id=b.owner_id and dr.role='receiver' and not dr.revoked
       where (a.owner_id,a.peer)=(s,r) and a.nonce_hash=decode(body->>'nonce_hash','hex')
         and a.self_fp=body->>'sender_fp' and b.self_fp=body->>'receiver_fp'
     ) then return '{"status":403}'; end if;
     if not route_active then
       update relay_private.routes set active=true where sender=s and receiver=r;
       insert into relay_private.audit(actor,action,target,peer) values(admin_id,op,s,r);
     end if;
     return success;
   end if;
   if route_active is null or (op='close-window' and not route_active) then return success; end if;
   if op='unpair' then
     delete from relay_private.confirmations where (owner_id,peer) in ((s,r),(r,s));
     if not found and not route_active then return success; end if;
     update relay_private.routes set active=false where sender=s and receiver=r;
     delete from relay_private.mailbox where (src=s and dst=r) or (src=r and dst=s);
   end if;
   insert into relay_private.controls(owner_id,peer,type) values
     (s,r,case when op='unpair' then 'peer_revoked' else 'close' end),
     (r,s,case when op='unpair' then 'peer_revoked' else 'close' end);
   insert into relay_private.audit(actor,action,target,peer) values(admin_id,op,s,r);
 end if;
 return success;
end $$;
revoke all on all functions in schema relay_private from public,anon,authenticated;
revoke all on function public.relay_access_control(text,jsonb,text,uuid,text,inet) from public,anon,authenticated;
grant execute on function public.relay_access_control(text,jsonb,text,uuid,text,inet) to service_role;
commit;
