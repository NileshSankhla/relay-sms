begin;
create extension if not exists pg_cron;
select cron.schedule('relay-v2-private-cleanup','* * * * *','select relay_private.cleanup()');
commit;
