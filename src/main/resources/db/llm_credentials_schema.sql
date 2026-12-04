-- Immutable, application-scoped encrypted model credentials. Plaintext is never persisted here.
CREATE TABLE IF NOT EXISTS hr_llm_credential (
 id bigint PRIMARY KEY,
 tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 reference varchar(64) NOT NULL,
 cipher_text text NOT NULL CHECK (length(cipher_text) BETWEEN 40 AND 32768),
 key_id varchar(120) NOT NULL,
 encryption_format varchar(40) NOT NULL DEFAULT 'aes-256-gcm-v1' CHECK (encryption_format='aes-256-gcm-v1'),
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK (actor_type IN ('employee','system')),
 UNIQUE (tenant_id,application_id,reference), UNIQUE (tenant_id,application_id,id),
 CHECK (reference ~ '^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$')
);
