\set ON_ERROR_STOP on

-- Fresh, isolated local cluster only. Do not take over an existing database.
do $$
begin
    if current_database() <> 'postgres'
        or exists (select 1 from pg_database where datname in ('bidflow', 'bidflow_catalog'))
        or exists (select 1 from pg_roles where rolname in (
            'bidflow_auction_owner', 'bidflow_auction_runtime', 'bidflow_catalog_owner', 'bidflow_catalog_runtime'
        )) then
        raise exception 'Catalog isolation bootstrap requires a fresh local cluster';
    end if;
end
$$;

\getenv auction_owner_password AUCTION_OWNER_PASSWORD
\getenv auction_runtime_password AUCTION_RUNTIME_PASSWORD
\getenv catalog_owner_password CATALOG_OWNER_PASSWORD
\getenv catalog_runtime_password CATALOG_RUNTIME_PASSWORD

select count(distinct password) = 4 and bool_and(length(password) > 0) as credentials_valid
from (values (:'auction_owner_password'), (:'auction_runtime_password'),
             (:'catalog_owner_password'), (:'catalog_runtime_password')) as credentials(password)
\gset
\if :credentials_valid
\else
do $$ begin raise exception 'Four distinct non-empty local role passwords required'; end $$;
\endif

create role bidflow_auction_owner login password :'auction_owner_password';
create role bidflow_auction_runtime login password :'auction_runtime_password';
create role bidflow_catalog_owner login password :'catalog_owner_password';
create role bidflow_catalog_runtime login password :'catalog_runtime_password';

create database bidflow owner bidflow_auction_owner;
create database bidflow_catalog owner bidflow_catalog_owner;
revoke all on database bidflow, bidflow_catalog from public;
grant connect on database bidflow to bidflow_auction_runtime;
grant connect on database bidflow_catalog to bidflow_catalog_runtime;

\connect bidflow
revoke all on schema public from public;
grant usage on schema public to bidflow_auction_runtime;

\connect bidflow_catalog
revoke all on schema public from public;
grant usage on schema public to bidflow_catalog_runtime;
