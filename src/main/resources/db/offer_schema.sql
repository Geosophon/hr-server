CREATE TABLE IF NOT EXISTS hr_offer_template (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 name varchar(120) NOT NULL, status varchar(20) NOT NULL CHECK(status IN ('enabled','disabled')),
 revision int NOT NULL DEFAULT 1, is_default boolean NOT NULL DEFAULT false, current_version_id bigint,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS hr_offer_template_default ON hr_offer_template(tenant_id,application_id) WHERE is_default AND status='enabled';
CREATE TABLE IF NOT EXISTS hr_offer_template_version (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 template_id bigint NOT NULL REFERENCES hr_offer_template(id), version_no int NOT NULL, content text NOT NULL,
 variables jsonb NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(template_id,version_no)
);
CREATE TABLE IF NOT EXISTS hr_offer (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 application_record_id bigint NOT NULL REFERENCES hr_application(id), candidate_id bigint NOT NULL REFERENCES hr_candidate(id), job_id bigint NOT NULL REFERENCES hr_job(id),
 owner_id bigint NOT NULL, owner_name varchar(200) NOT NULL,
 state varchar(20) NOT NULL CHECK(state IN ('draft','sent','accepted','declined','expired','revoked')),
 revision int NOT NULL DEFAULT 1, draft_data jsonb NOT NULL DEFAULT '{}', current_version_id bigint,
 approved_revision int, approved_by bigint, approved_name varchar(200), approved_at timestamp, approval_reason varchar(2000), internal_note varchar(2000),
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,application_record_id)
);
CREATE TABLE IF NOT EXISTS hr_offer_version (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 offer_id bigint NOT NULL REFERENCES hr_offer(id), version_no int NOT NULL, snapshot jsonb NOT NULL,
 template_version_id bigint REFERENCES hr_offer_template_version(id), state varchar(20) NOT NULL CHECK(state IN ('sent','accepted','declined','expired','revoked')),
 sent_at timestamp NOT NULL, expires_at timestamp NOT NULL,
 response varchar(20) CHECK(response IN ('accepted','declined')), response_source varchar(20), responded_at timestamp, recorded_at timestamp,
 response_actor_id bigint, response_actor_type varchar(20), response_method varchar(40), response_note varchar(2000), proof_asset_ids jsonb NOT NULL DEFAULT '[]',
 revoked_at timestamp, revocation_reason varchar(2000), cancellation_party varchar(20),
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(offer_id,version_no), CHECK(expires_at>sent_at)
);
CREATE INDEX IF NOT EXISTS hr_offer_due ON hr_offer_version(tenant_id,application_id,expires_at) WHERE state='sent';
CREATE INDEX IF NOT EXISTS hr_offer_job ON hr_offer(tenant_id,application_id,job_id,update_time DESC);
ALTER TABLE hr_application ADD COLUMN IF NOT EXISTS current_offer_id bigint REFERENCES hr_offer(id);
ALTER TABLE hr_notification_task ADD COLUMN IF NOT EXISTS offer_id bigint REFERENCES hr_offer(id);
ALTER TABLE hr_notification_task ADD COLUMN IF NOT EXISTS offer_version_id bigint REFERENCES hr_offer_version(id);
