-- The restricted role vectorization-service logs in as: the rag schema only, no business tables.
-- Same grants as docker/postgres/010_init_rag.sql (local).
-- Runs in pocdb, after vectorization-service/schema/rag_schema.sql (see scripts/aws/db_setup.sh).
-- Safe to run again, like setup.sql.
SELECT 'CREATE ROLE rag LOGIN' WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'rag') \gexec
ALTER ROLE rag PASSWORD :'rag_pw';
GRANT CONNECT ON DATABASE pocdb TO rag;
GRANT USAGE ON SCHEMA rag, public TO rag;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA rag TO rag;
ALTER DEFAULT PRIVILEGES IN SCHEMA rag GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO rag;
ALTER ROLE rag IN DATABASE pocdb SET search_path = rag, public;
