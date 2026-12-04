-- AI frontier digest additive schema. Runtime access uses Anyline.

CREATE TABLE IF NOT EXISTS hr_ai_digest_settings (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL,
 categories jsonb NOT NULL, recipient_ids jsonb NOT NULL, revision int NOT NULL DEFAULT 1,
 UNIQUE(tenant_id,application_id)
);

CREATE TABLE IF NOT EXISTS hr_ai_digest_source (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL,
 code varchar(64) NOT NULL, url varchar(600) NOT NULL, adapter varchar(30) NOT NULL,
 enabled boolean NOT NULL DEFAULT true, etag varchar(500), last_modified varchar(200),
 next_poll_at timestamp NOT NULL, last_success_at timestamp, lease_token varchar(40), lease_until timestamp,
 state varchar(30) NOT NULL DEFAULT 'pending', error_message varchar(300),
 UNIQUE(tenant_id,application_id,code)
);

CREATE TABLE IF NOT EXISTS hr_ai_digest_candidate (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL,
 source_id bigint NOT NULL REFERENCES hr_ai_digest_source(id), external_id varchar(1000) NOT NULL,
 canonical_url varchar(1000) NOT NULL, title varchar(500) NOT NULL, source_name varchar(200) NOT NULL,
 published_at timestamp NOT NULL, content varchar(16000) NOT NULL, content_hash varchar(64) NOT NULL,
 UNIQUE(tenant_id,application_id,source_id,external_id)
);

CREATE TABLE IF NOT EXISTS hr_ai_digest (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL,
 business_date date NOT NULL, trigger_kind varchar(20) NOT NULL, requested_by bigint NOT NULL,
 request_key varchar(100), config_snapshot jsonb NOT NULL, input_hash varchar(64) NOT NULL,
 window_start timestamp NOT NULL, window_end timestamp NOT NULL, state varchar(30) NOT NULL DEFAULT 'queued',
 stage varchar(30) NOT NULL DEFAULT 'collect', call_refs jsonb NOT NULL DEFAULT '{}',
 lease_token varchar(40), lease_until timestamp, available_at timestamp NOT NULL,
 title varchar(200) NOT NULL, observation varchar(3000) NOT NULL DEFAULT '',
 target_count int NOT NULL, item_count int NOT NULL DEFAULT 0, generated_at timestamp, published_at timestamp,
 error_message varchar(1000), degradation varchar(2000) NOT NULL DEFAULT '',
 CHECK(trigger_kind IN ('daily','manual'))
);

CREATE TABLE IF NOT EXISTS hr_ai_digest_item (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL,
 digest_id bigint NOT NULL REFERENCES hr_ai_digest(id), candidate_id bigint NOT NULL REFERENCES hr_ai_digest_candidate(id),
 position int NOT NULL, category varchar(30) NOT NULL, event_key varchar(500) NOT NULL, content_snapshot jsonb NOT NULL,
 UNIQUE(tenant_id,application_id,digest_id,position), UNIQUE(tenant_id,application_id,digest_id,event_key)
);

CREATE TABLE IF NOT EXISTS hr_ai_digest_recipient (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL,
 digest_id bigint NOT NULL REFERENCES hr_ai_digest(id), employee_id bigint NOT NULL,
 recipient_name varchar(200) NOT NULL, identity_snapshot jsonb NOT NULL, notification_task_id bigint REFERENCES hr_notification_task(id),
 UNIQUE(tenant_id,application_id,digest_id,employee_id)
);

CREATE UNIQUE INDEX IF NOT EXISTS hr_ai_digest_daily_unique ON hr_ai_digest(tenant_id,application_id,business_date) WHERE trigger_kind='daily';
CREATE UNIQUE INDEX IF NOT EXISTS hr_ai_digest_manual_unique ON hr_ai_digest(tenant_id,application_id,requested_by,request_key) WHERE trigger_kind='manual';
CREATE INDEX IF NOT EXISTS hr_ai_digest_due ON hr_ai_digest(tenant_id,application_id,state,available_at);
CREATE INDEX IF NOT EXISTS hr_ai_digest_candidate_time ON hr_ai_digest_candidate(tenant_id,application_id,published_at);
CREATE INDEX IF NOT EXISTS hr_ai_digest_recipient_user ON hr_ai_digest_recipient(tenant_id,application_id,employee_id,digest_id);
