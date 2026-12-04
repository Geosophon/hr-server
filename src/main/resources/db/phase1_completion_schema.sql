-- Additive local HR migration. No default personnel grants or candidate consent.
CREATE TABLE IF NOT EXISTS hr_employee_scope (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 employee_id bigint NOT NULL, role_id varchar(40) NOT NULL, job_id bigint NOT NULL DEFAULT 0,
 enabled boolean NOT NULL DEFAULT true, revision int NOT NULL DEFAULT 1,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,employee_id,role_id,job_id),
 CHECK(role_id IN ('hr_recruiter','hr_approver','hr_settings','hr_operator','hr_manager','hr_general_manager'))
);
CREATE TABLE IF NOT EXISTS hr_offline_resume (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 candidate_id bigint NOT NULL REFERENCES hr_candidate(id), job_id bigint NOT NULL REFERENCES hr_job(id),
 application_record_id bigint REFERENCES hr_application(id), asset_id bigint REFERENCES hr_asset(id),
 parse_id bigint REFERENCES hr_resume_parse(id), source varchar(200) NOT NULL, import_key varchar(100) NOT NULL,
 state varchar(30) NOT NULL DEFAULT 'awaiting_file', archived boolean NOT NULL DEFAULT false, file_name varchar(180) NOT NULL DEFAULT '', revision int NOT NULL DEFAULT 1,
 claim_hash char(64), claim_phone varchar(30), expires_at timestamp, claimed_at timestamp, claimed_by bigint,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,import_key), UNIQUE(candidate_id), UNIQUE(claim_hash)
);
CREATE TABLE IF NOT EXISTS hr_claim_attempt (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 candidate_id bigint NOT NULL REFERENCES hr_candidate(id), window_start timestamp NOT NULL, attempts int NOT NULL DEFAULT 0,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,candidate_id)
);
CREATE TABLE IF NOT EXISTS hr_company_profile (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 name varchar(120) NOT NULL, summary varchar(500) NOT NULL DEFAULT '', content text NOT NULL,
 contact varchar(300) NOT NULL DEFAULT '', status varchar(20) NOT NULL DEFAULT 'draft', revision int NOT NULL DEFAULT 1,
 archived boolean NOT NULL DEFAULT false,
 version_no int NOT NULL DEFAULT 0, published_at timestamp,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 CHECK(status IN ('draft','published','withdrawn'))
);
CREATE INDEX IF NOT EXISTS hr_offline_job_state ON hr_offline_resume(tenant_id,application_id,job_id,state,found_time DESC);
CREATE INDEX IF NOT EXISTS hr_employee_scope_lookup ON hr_employee_scope(tenant_id,application_id,employee_id,enabled,role_id);

ALTER TABLE hr_resume_version ADD COLUMN IF NOT EXISTS confirmation_source varchar(40) NOT NULL DEFAULT 'candidate_confirmed';

-- Current batches and historical lists share recoverably archived intake records.
ALTER TABLE hr_offline_resume ADD COLUMN IF NOT EXISTS archived boolean NOT NULL DEFAULT false;
ALTER TABLE hr_offline_resume ADD COLUMN IF NOT EXISTS file_name varchar(180) NOT NULL DEFAULT '';

-- Current binding codes are shown only in the scoped staff application list.
ALTER TABLE hr_offline_resume ADD COLUMN IF NOT EXISTS claim_code varchar(16);

-- Optional job recommendation before HR confirms a concrete job.
ALTER TABLE hr_offline_resume ALTER COLUMN job_id DROP NOT NULL;
ALTER TABLE hr_offline_resume ADD COLUMN IF NOT EXISTS recommend_jobs boolean NOT NULL DEFAULT false;
