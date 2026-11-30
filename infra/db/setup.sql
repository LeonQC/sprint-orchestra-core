-- Setup of a new, empty RDS instance, run by scripts/aws/db_setup.sh as orchestra_admin.
-- Every later `up` restores a snapshot that already has all of this.
-- Safe to run again (e.g. when a first `up` failed after this step): what exists is kept, and the
-- role passwords are set to the current values in orchestra/app.
-- Passwords arrive as psql variables (:'app_pw' etc.), so none is written in this file.
-- db_setup.sh sends this file, then vectorization-service/schema/rag_schema.sql, then rag_role.sql.

-- Each service logs in as its own role; none of them is the admin.
--   poc:     jira-backend (owns the business tables via Flyway), ai-service checkpoints
--   litellm: the gateway's keys and spend
-- (Phoenix keeps its traces on its own pod's disk on AWS, so it has no role here.)
-- \gexec runs each row the SELECT returns as a statement, so a missing role or database is created
-- and an existing one is skipped (CREATE ROLE / CREATE DATABASE have no IF NOT EXISTS).
SELECT format('CREATE ROLE %I LOGIN', r) FROM unnest(ARRAY['poc', 'litellm']) AS r
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = r) \gexec

ALTER ROLE poc PASSWORD :'app_pw';
ALTER ROLE litellm PASSWORD :'litellm_pw';

-- The RDS admin isn't a real superuser: it may only create a database owned by a role it belongs to.
GRANT poc, litellm TO orchestra_admin;

SELECT 'CREATE DATABASE litellm OWNER litellm' WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = 'litellm') \gexec
SELECT 'CREATE DATABASE pocdb OWNER poc' WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = 'pocdb') \gexec

-- The rest happens inside pocdb. The admin installs every extension the services use, so none of
-- them depends on what a non-admin role may install on RDS. Flyway's own CREATE EXTENSION IF NOT
-- EXISTS (V26 pg_trgm, V35 pgcrypto) then does nothing.
\c pocdb
CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA public;
CREATE EXTENSION IF NOT EXISTS pg_trgm WITH SCHEMA public;
CREATE EXTENSION IF NOT EXISTS pgcrypto WITH SCHEMA public;
SELECT extversion AS pgvector_version FROM pg_extension WHERE extname = 'vector';
