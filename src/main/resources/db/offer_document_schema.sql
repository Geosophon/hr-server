ALTER TABLE hr_offer_template_version ADD COLUMN IF NOT EXISTS document_json jsonb;
ALTER TABLE hr_offer_template_version ADD COLUMN IF NOT EXISTS content_format varchar(30) NOT NULL DEFAULT 'plain';
CREATE TABLE IF NOT EXISTS hr_offer_document_task (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 source_scope varchar(20) NOT NULL CHECK(source_scope IN ('template','draft','version')),
 source_id bigint NOT NULL, source_revision int NOT NULL, content_hash char(64) NOT NULL,
 render_version varchar(80) NOT NULL, draft boolean NOT NULL, payload jsonb NOT NULL,
 state varchar(20) NOT NULL CHECK(state IN ('pending','running','succeeded','failed')),
 attempts int NOT NULL DEFAULT 0, lease_until timestamp, attempt_token varchar(40), available_at timestamp NOT NULL,
 storage_key varchar(40), error_message varchar(500),
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,source_scope,source_id,source_revision,content_hash,render_version,draft)
);
CREATE INDEX IF NOT EXISTS hr_offer_document_pending ON hr_offer_document_task(available_at) WHERE state IN ('pending','running');
CREATE TABLE IF NOT EXISTS hr_offer_document_ticket (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 task_id bigint NOT NULL REFERENCES hr_offer_document_task(id), format varchar(10) NOT NULL CHECK(format IN ('pdf','docx')),
 principal_id bigint NOT NULL, principal_name varchar(200) NOT NULL, principal_type varchar(20) NOT NULL,
 source_session_id bigint, token_hash char(64) NOT NULL UNIQUE, expires_at timestamp NOT NULL, used_at timestamp,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL
);
