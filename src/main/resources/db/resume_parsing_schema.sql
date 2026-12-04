CREATE TABLE IF NOT EXISTS hr_resume_parse (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 candidate_id bigint NOT NULL, asset_id bigint NOT NULL, agent_version_id bigint,
 state varchar(24) NOT NULL CHECK(state IN ('pending','running','blocked','failed','unknown','needs_manual','needs_review','cancelled')),
 revision int NOT NULL DEFAULT 1, attempts int NOT NULL DEFAULT 0, lease_until timestamp,
 output jsonb, error_code varchar(80),
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('candidate','employee','system')),
 UNIQUE(tenant_id,application_id,asset_id), UNIQUE(tenant_id,application_id,id),
 FOREIGN KEY(candidate_id) REFERENCES hr_candidate(id), FOREIGN KEY(asset_id) REFERENCES hr_asset(id),
 FOREIGN KEY(tenant_id,application_id,agent_version_id) REFERENCES hr_agent_version(tenant_id,application_id,id)
);
CREATE INDEX IF NOT EXISTS hr_resume_parse_pending_idx ON hr_resume_parse(tenant_id,application_id,state,found_time);
ALTER TABLE hr_candidate ADD COLUMN IF NOT EXISTS contact_phone varchar(40);
ALTER TABLE hr_candidate ADD COLUMN IF NOT EXISTS contact_status varchar(24);
ALTER TABLE hr_candidate ADD COLUMN IF NOT EXISTS contact_confirmed_at timestamp;
ALTER TABLE hr_resume_version ADD COLUMN IF NOT EXISTS parse_id bigint REFERENCES hr_resume_parse(id);
ALTER TABLE hr_resume_version ADD COLUMN IF NOT EXISTS contact_phone varchar(40);
ALTER TABLE hr_resume_parse ADD COLUMN IF NOT EXISTS parse_trace jsonb NOT NULL DEFAULT '{}'::jsonb;
