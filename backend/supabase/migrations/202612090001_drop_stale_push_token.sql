-- Remove a stale or invalid FCM registration token permanently rejected by FCM HTTP v1.
begin;

create function public.relay_drop_push_token(stale_token text) returns boolean
language plpgsql security definer set search_path=pg_catalog,pg_temp as $$
declare
 removed integer;
begin
 if stale_token is null or length(stale_token) not between 1 and 2048 then
  return false;
 end if;
 delete from relay_private.push_tokens where token=stale_token;
 get diagnostics removed=row_count;
 return removed>0;
end $$;

revoke all on function public.relay_drop_push_token(text) from public,anon,authenticated;
grant execute on function public.relay_drop_push_token(text) to service_role;

commit;
