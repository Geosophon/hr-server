-- One draft or active SMS configuration per trusted recruitment tenant/application.
CREATE TABLE IF NOT EXISTS hr_sms_configuration (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 enabled boolean NOT NULL DEFAULT false, sign_name varchar(100) NOT NULL DEFAULT '',
 template_code varchar(64) NOT NULL DEFAULT '', code_param varchar(64) NOT NULL DEFAULT 'code', expire_param varchar(64) NOT NULL DEFAULT '',
 credential_cipher text, key_id varchar(120), revision integer NOT NULL DEFAULT 1,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(32) NOT NULL,
 UNIQUE(tenant_id,application_id),
 CHECK (NOT enabled OR (sign_name<>'' AND template_code<>'' AND code_param<>'' AND credential_cipher IS NOT NULL))
);
