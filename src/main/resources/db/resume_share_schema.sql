CREATE TABLE IF NOT EXISTS hr_resume_share (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 application_record_id bigint NOT NULL REFERENCES hr_application(id), source_kind varchar(40) NOT NULL, source_id bigint NOT NULL,
 snapshot_html text NOT NULL, snapshot_hash varchar(64) NOT NULL, mask_version varchar(20) NOT NULL,
 token_hash varchar(64) NOT NULL, token_cipher text NOT NULL, key_id varchar(100) NOT NULL,
 request_key varchar(100) NOT NULL, request_hash varchar(64) NOT NULL, expires_at timestamp NOT NULL, revoked_at timestamp,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,token_hash), UNIQUE(tenant_id,application_id,founder,request_key)
);
CREATE INDEX IF NOT EXISTS hr_resume_share_owner_idx ON hr_resume_share(tenant_id,application_id,founder,source_kind,source_id,id);
