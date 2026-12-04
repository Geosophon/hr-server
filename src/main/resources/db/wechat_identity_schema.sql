ALTER TABLE hr_candidate ALTER COLUMN phone DROP NOT NULL;
ALTER TABLE hr_candidate_session ADD COLUMN IF NOT EXISTS identity_provider varchar(30) NOT NULL DEFAULT 'legacy_sms';
ALTER TABLE hr_candidate_session ADD COLUMN IF NOT EXISTS identity_appid varchar(64);
CREATE UNIQUE INDEX IF NOT EXISTS hr_candidate_scope_id ON hr_candidate(tenant_id,application_id,id);
CREATE TABLE IF NOT EXISTS hr_candidate_identity (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 candidate_id bigint NOT NULL, provider varchar(30) NOT NULL, appid varchar(64) NOT NULL,
 openid varchar(128) NOT NULL, unionid varchar(128),
 founder bigint NOT NULL, founder_name varchar(100) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(100) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,provider,appid,openid),
 FOREIGN KEY(tenant_id,application_id,candidate_id) REFERENCES hr_candidate(tenant_id,application_id,id)
);
CREATE TABLE IF NOT EXISTS hr_wechat_oauth_state (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 state_hash char(64) NOT NULL UNIQUE, browser_hash char(64) NOT NULL, appid varchar(64) NOT NULL,
 return_path varchar(300) NOT NULL, expires_at timestamp NOT NULL, used_at timestamp,
 founder bigint NOT NULL, founder_name varchar(100) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(100) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL
);
