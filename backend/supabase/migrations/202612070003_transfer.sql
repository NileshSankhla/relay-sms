-- Opaque mailbox transfer: send and fetch. The relay stores sealed blobs only.
-- It checks identity, role direction, an approved route, sizes, idempotency and a queue cap.
-- It never decrypts, parses or re-serialises a blob.
begin;

create table relay_private.sent_ids (
 src relay_private.id not null references relay_private.installations,
 client_msg_id relay_private.id not null,
 created_at timestamptz not null default statement_timestamp(),
 primary key(src, client_msg_id)
);
create index on relay_private.sent_ids(created_at);
alter table relay_private.sent_ids enable row level security;
alter table relay_private.sent_ids force row level security;
revoke all on relay_private.sent_ids from public,anon,authenticated;

-- Same body as the previous cleanup plus the dedupe table. Dedupe records outlive
-- the longest blob TTL (30 minutes) so a retry after acknowledgement is still a no-op.
create or replace function relay_private.cleanup() returns void
language plpgsql security definer set search_path=pg_catalog,pg_temp as $$
begin
 delete from relay_private.invites where expires_at<=statement_timestamp();
 delete from relay_private.mailbox where created_at+
   case kind when 'msg' then interval '15 minutes' else interval '30 minutes' end<=statement_timestamp();
 delete from relay_private.controls where issued_at<=statement_timestamp()-interval '24 hours';
 delete from relay_private.sent_ids where created_at<=statement_timestamp()-interval '2 hours';
 delete from relay_private.budgets where bucket<floor(extract(epoch from statement_timestamp())/60)::bigint-1;
end $$;

create function public.relay_transfer(op text, body jsonb, digest_hex text default null,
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
       case mb.kind when 'msg' then interval '15 minutes' else interval '30 minutes' end > statement_timestamp();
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

revoke all on function public.relay_transfer(text,jsonb,text,inet) from public,anon,authenticated;
grant execute on function public.relay_transfer(text,jsonb,text,inet) to service_role;
commit;
