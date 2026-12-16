-- Extend msg transit TTL to 60m and sent_ids dedupe to 3h, support 0..525600 invite TTLs (0 = non-expiring),
-- and expose boolean has_push_token readiness metadata in registry without leaking tokens.
begin;

create or replace function relay_private.cleanup() returns void
language plpgsql security definer set search_path=pg_catalog,pg_temp as $$
begin
 delete from relay_private.invites where expires_at<=statement_timestamp();
 delete from relay_private.mailbox where created_at+
   case kind when 'msg' then interval '60 minutes' else interval '30 minutes' end<=statement_timestamp();
 delete from relay_private.controls where issued_at<=statement_timestamp()-interval '24 hours';
 delete from relay_private.sent_ids where created_at<=statement_timestamp()-interval '3 hours';
 delete from relay_private.budgets where bucket<floor(extract(epoch from statement_timestamp())/60)::bigint-1;
end $$;

create or replace function public.relay_transfer(op text, body jsonb, digest_hex text default null,
 trusted_ip inet default null)
returns jsonb language plpgsql security definer set search_path=pg_catalog,pg_temp as $$
declare
 dev relay_private.installations;
 peer relay_private.installations;
 supplied bytea;
 expected bytea;
 diff integer := 0;
 payload bytea;
 k text;
 allowed boolean;
 queued integer;
 new_id text;
 wake text;
 m relay_private.mailbox;
begin
 if op is null or op not in ('send','fetch') then return '{"status":403}'; end if;
 if digest_hex is null or digest_hex !~ '^[0-9a-f]{64}$' then return '{"status":401}'; end if;
 supplied:=decode(digest_hex,'hex');
 -- Credential lookup precedes every device budget, as in relay_access_control.
 select * into dev from relay_private.installations where credential_hash=supplied and not revoked for share;
 expected:=coalesce(dev.credential_hash,decode(repeat('00',32),'hex'));
 for i in 0..31 loop diff:=diff|(get_byte(supplied,i)#get_byte(expected,i)); end loop;
 if dev.id is null or diff<>0 then
   if not relay_private.consume('authfail:'||coalesce(host(trusted_ip),'global'),120) then return '{"status":429}'; end if;
   return '{"status":401}';
 end if;
 if not relay_private.consume('device:'||dev.id||':'||op, case op when 'send' then 60 else 120 end) then
   return '{"status":429}';
 end if;

 if op='fetch' then
   if jsonb_typeof(body->'id') is distinct from 'string' or (body->>'id') !~ '^[0-9a-f]{32}$' then
     return '{"status":400}';
   end if;
   select mb.* into m from relay_private.mailbox mb
     join relay_private.routes p on p.active and
       ((mb.kind in ('msg','ack') and p.sender=mb.src and p.receiver=mb.dst) or
        (mb.kind='window' and p.receiver=mb.src and p.sender=mb.dst))
     join relay_private.installations source on source.id=mb.src and not source.revoked
     where mb.id=body->>'id' and mb.dst=dev.id and mb.created_at +
       case mb.kind when 'msg' then interval '60 minutes' else interval '30 minutes' end > statement_timestamp();
   if not found then return '{"status":404}'; end if;
   return jsonb_build_object('status',200,'body',jsonb_build_object(
     'id',m.id,'from',m.src,'kind',m.kind,'blob',encode(m.blob,'hex')));
 end if;

 -- send
 if jsonb_typeof(body->'to') is distinct from 'string' or (body->>'to') !~ '^[0-9a-f]{32}$'
   or jsonb_typeof(body->'client_msg_id') is distinct from 'string' or (body->>'client_msg_id') !~ '^[0-9a-f]{32}$'
   or jsonb_typeof(body->'kind') is distinct from 'string' or (body->>'kind') not in ('msg','window','ack')
   or jsonb_typeof(body->'blob') is distinct from 'string' or (body->>'blob') !~ '^([0-9a-f]{2})+$'
 then return '{"status":400}'; end if;
 k:=body->>'kind';
 if octet_length(body->>'blob')>2*8474 then return '{"status":400}'; end if;
 payload:=decode(body->>'blob','hex');
 if get_byte(payload,0)<>2
   or (k='msg' and octet_length(payload) not between 218 and 8474)
   or (k<>'msg' and octet_length(payload)<>187) then return '{"status":400}'; end if;

 select * into peer from relay_private.installations where id=body->>'to' and not revoked for share;
 if peer.id is null then return '{"status":403}'; end if;
 -- Direction: msg and ack travel sender to receiver; window travels receiver to sender.
 if k in ('msg','ack') then allowed:=(dev.role='sender' and peer.role='receiver');
 else allowed:=(dev.role='receiver' and peer.role='sender'); end if;
 if not allowed then return '{"status":403}'; end if;
 perform 1 from relay_private.routes where active
   and sender=case when dev.role='sender' then dev.id else peer.id end
   and receiver=case when dev.role='sender' then peer.id else dev.id end for share;
 if not found then return '{"status":403}'; end if;

 -- Serialise sends per recipient so the queue cap is exact. An advisory lock takes no
 -- row lock, so opposite-direction sends cannot deadlock against each other.
 perform pg_advisory_xact_lock(716402, hashtext(peer.id));
 -- A retry of an already accepted client_msg_id is a no-op, including after the blob
 -- was acknowledged and deleted. It must not wake the peer again.
 if exists(select from relay_private.sent_ids where src=dev.id and client_msg_id=body->>'client_msg_id') then
   return '{"status":200,"body":{"ok":true,"wake":null}}';
 end if;
 select count(*) into queued from relay_private.mailbox where dst=peer.id;
 if queued>=200 then return '{"status":429}'; end if;
 insert into relay_private.sent_ids(src,client_msg_id) values(dev.id,body->>'client_msg_id');
 new_id:=encode(extensions.gen_random_bytes(16),'hex');
 insert into relay_private.mailbox(id,src,dst,kind,blob,client_msg_id)
   values(new_id,dev.id,peer.id,k,payload,body->>'client_msg_id');
 select token into wake from relay_private.push_tokens where owner_id=peer.id;
 return jsonb_build_object('status',200,'body',jsonb_build_object('ok',true,'wake',wake));
end $$;

create or replace function public.relay_access_control(op text, body jsonb, digest_hex text default null,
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
           where m.dst=dev.id and m.created_at + case m.kind when 'msg' then interval '60 minutes' else interval '30 minutes' end >statement_timestamp()),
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
   if jsonb_typeof(body->'ttl_minutes') is distinct from 'number'
     or (body->>'ttl_minutes') !~ '^[0-9]{1,6}$'
     or (body->>'ttl_minutes')::integer > 525600 then
     return '{"status":400}';
   end if;
   insert into relay_private.invites values(decode(body->>'invite_hash','hex'),body->>'role',body->>'label',
       case when (body->>'ttl_minutes')::integer=0 then '9999-12-31T23:59:59Z'::timestamptz
         else statement_timestamp() + (body->>'ttl_minutes')::integer * interval '1 minute' end);
   insert into relay_private.audit(actor,action) values(admin_id,op);
   return success;
 end if;
 if op='registry' then
   return jsonb_build_object('status',200,'body',jsonb_build_object('installations',
    (select coalesce(jsonb_agg(jsonb_build_object(
      'id',i.id,
      'role',i.role,
      'label',i.label,
      'revoked',i.revoked,
      'has_push_token',exists(select 1 from relay_private.push_tokens pt where pt.owner_id=i.id)
     ) order by i.id),'[]') from relay_private.installations i),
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

revoke all on function relay_private.cleanup() from public,anon,authenticated;
revoke all on function public.relay_transfer(text,jsonb,text,inet) from public,anon,authenticated;
grant execute on function public.relay_transfer(text,jsonb,text,inet) to service_role;
revoke all on function public.relay_access_control(text,jsonb,text,uuid,text,inet) from public,anon,authenticated;
grant execute on function public.relay_access_control(text,jsonb,text,uuid,text,inet) to service_role;

commit;
