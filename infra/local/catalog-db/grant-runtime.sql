\set ON_ERROR_STOP on

-- Local rehearsal convenience only; verification uses each owner connection.
\connect bidflow
set role bidflow_auction_owner;
\ir grant-auction-runtime.sql
reset role;

\connect bidflow_catalog
set role bidflow_catalog_owner;
\ir grant-catalog-runtime.sql
reset role;
