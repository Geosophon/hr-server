-- Additive only. No mailbox is configured or enabled by this migration.
CREATE TABLE IF NOT EXISTS hr_mail_connection (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 name varchar(120) NOT NULL, provider varchar(32) NOT NULL DEFAULT 'tencent', email varchar(254) NOT NULL,
 host varchar(254) NOT NULL, port integer NOT NULL DEFAULT 993 CHECK(port=993), folder varchar(255) NOT NULL DEFAULT 'INBOX',
 credential_ref varchar(64), owner_id bigint NOT NULL, enabled boolean NOT NULL DEFAULT false,
 scope_version integer NOT NULL DEFAULT 1, capture_mode varchar(16) NOT NULL DEFAULT 'new_only', since_at timestamp,
 interval_seconds integer NOT NULL DEFAULT 300 CHECK(interval_seconds BETWEEN 60 AND 3600),
 rules_config jsonb NOT NULL DEFAULT '{}', rules_revision integer NOT NULL DEFAULT 1,
 uid_validity bigint, history_upper_uid bigint, scan_uid bigint NOT NULL DEFAULT 0, initialized boolean NOT NULL DEFAULT false,
 next_sync_at timestamp NOT NULL DEFAULT (current_timestamp AT TIME ZONE 'UTC'), last_sync_at timestamp,
 tested_revision integer, health varchar(40) NOT NULL DEFAULT 'untested', error_code varchar(80),
 lease_token varchar(64), lease_until timestamp, revision integer NOT NULL DEFAULT 1,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(32) NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS hr_mail_connection_scope_uq ON hr_mail_connection(tenant_id,application_id,host,lower(email),folder);
CREATE INDEX IF NOT EXISTS hr_mail_connection_due ON hr_mail_connection(tenant_id,application_id,enabled,next_sync_at);
CREATE TABLE IF NOT EXISTS hr_mail_credential (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 connection_id bigint NOT NULL, reference varchar(64) NOT NULL, cipher_text text NOT NULL, key_id varchar(120) NOT NULL, encryption_format varchar(64) NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(32) NOT NULL,
 UNIQUE(tenant_id,application_id,reference)
);
CREATE TABLE IF NOT EXISTS hr_mail_message (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 connection_id bigint NOT NULL, scope_version integer NOT NULL, uid_validity bigint NOT NULL, uid bigint NOT NULL,
 message_id_header varchar(1000), subject text NOT NULL, sender varchar(1000), internal_date timestamp,
 header_snapshot jsonb NOT NULL DEFAULT '{}', rule_snapshot jsonb NOT NULL DEFAULT '{}',
 title_decision varchar(20) NOT NULL DEFAULT 'uncertain', body_decision varchar(20), classification_result jsonb NOT NULL DEFAULT '{}', decision varchar(20) NOT NULL DEFAULT 'uncertain',
 reason varchar(1000) NOT NULL DEFAULT '', phase varchar(20) NOT NULL DEFAULT 'header', state varchar(40) NOT NULL DEFAULT 'pending',
 body_storage_key varchar(255), body_hash varchar(64), truncated boolean NOT NULL DEFAULT false,
 active_call_id bigint, attempt integer NOT NULL DEFAULT 1, read_attempts integer NOT NULL DEFAULT 0, error_code varchar(80),
 available_at timestamp NOT NULL DEFAULT (current_timestamp AT TIME ZONE 'UTC'), lease_token varchar(64), lease_until timestamp,
 transfer_manifest jsonb NOT NULL DEFAULT '{}', revision integer NOT NULL DEFAULT 1,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(32) NOT NULL,
 UNIQUE(tenant_id,application_id,connection_id,scope_version,uid_validity,uid)
);
CREATE INDEX IF NOT EXISTS hr_mail_message_work ON hr_mail_message(tenant_id,application_id,state,available_at);
CREATE INDEX IF NOT EXISTS hr_mail_message_connection ON hr_mail_message(tenant_id,application_id,connection_id,found_time);
CREATE TABLE IF NOT EXISTS hr_mail_part (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 message_id bigint NOT NULL, part_path varchar(255) NOT NULL, file_name varchar(180) NOT NULL,
 content_id varchar(1000), disposition varchar(80), mime_type varchar(200), declared_size bigint, byte_size bigint,
 sha256 varchar(64), storage_key varchar(255), state varchar(40) NOT NULL DEFAULT 'candidate', error_code varchar(80), linked_asset_id bigint,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(32) NOT NULL,
 UNIQUE(tenant_id,application_id,message_id,part_path)
);
CREATE INDEX IF NOT EXISTS hr_mail_part_hash ON hr_mail_part(tenant_id,application_id,sha256);
CREATE TABLE IF NOT EXISTS hr_mail_event (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 connection_id bigint NOT NULL, message_id bigint, event_type varchar(64) NOT NULL, reason varchar(1000) NOT NULL DEFAULT '',
 before_revision integer, after_revision integer, payload jsonb NOT NULL DEFAULT '{}',
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(32) NOT NULL
);
CREATE INDEX IF NOT EXISTS hr_mail_event_message ON hr_mail_event(tenant_id,application_id,message_id,found_time);
CREATE TABLE IF NOT EXISTS hr_mail_file_ticket (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 message_id bigint NOT NULL, part_id bigint NOT NULL, token_hash varchar(64) NOT NULL, requester_id bigint NOT NULL,
 session_binding varchar(64) NOT NULL, expires_at timestamp NOT NULL, revoked_at timestamp,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(32) NOT NULL,
 UNIQUE(tenant_id,application_id,token_hash)
);
CREATE INDEX IF NOT EXISTS hr_mail_ticket_expiry ON hr_mail_file_ticket(expires_at);

-- Keep early development installations forward compatible; retain all captured data.
ALTER TABLE hr_mail_connection ADD COLUMN IF NOT EXISTS history_upper_uid bigint;
ALTER TABLE hr_mail_message ADD COLUMN IF NOT EXISTS classification_result jsonb NOT NULL DEFAULT '{}';
ALTER TABLE hr_mail_message ADD COLUMN IF NOT EXISTS read_attempts integer NOT NULL DEFAULT 0;
CREATE UNIQUE INDEX IF NOT EXISTS hr_mail_connection_scoped_id ON hr_mail_connection(tenant_id,application_id,id);
CREATE UNIQUE INDEX IF NOT EXISTS hr_mail_message_scoped_id ON hr_mail_message(tenant_id,application_id,id);
CREATE UNIQUE INDEX IF NOT EXISTS hr_mail_part_scoped_id ON hr_mail_part(tenant_id,application_id,message_id,id);
DO $$
BEGIN
 IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid='hr_mail_message'::regclass AND conname='hr_mail_message_connection_fk') THEN
  ALTER TABLE hr_mail_message ADD CONSTRAINT hr_mail_message_connection_fk FOREIGN KEY(tenant_id,application_id,connection_id) REFERENCES hr_mail_connection(tenant_id,application_id,id);
 END IF;
 IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid='hr_mail_credential'::regclass AND conname='hr_mail_credential_connection_fk') THEN
  ALTER TABLE hr_mail_credential ADD CONSTRAINT hr_mail_credential_connection_fk FOREIGN KEY(tenant_id,application_id,connection_id) REFERENCES hr_mail_connection(tenant_id,application_id,id) DEFERRABLE INITIALLY DEFERRED;
 END IF;
 IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid='hr_mail_part'::regclass AND conname='hr_mail_part_message_fk') THEN
  ALTER TABLE hr_mail_part ADD CONSTRAINT hr_mail_part_message_fk FOREIGN KEY(tenant_id,application_id,message_id) REFERENCES hr_mail_message(tenant_id,application_id,id);
 END IF;
 IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid='hr_mail_event'::regclass AND conname='hr_mail_event_connection_fk') THEN
  ALTER TABLE hr_mail_event ADD CONSTRAINT hr_mail_event_connection_fk FOREIGN KEY(tenant_id,application_id,connection_id) REFERENCES hr_mail_connection(tenant_id,application_id,id);
 END IF;
 IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid='hr_mail_file_ticket'::regclass AND conname='hr_mail_ticket_part_fk') THEN
  ALTER TABLE hr_mail_file_ticket ADD CONSTRAINT hr_mail_ticket_part_fk FOREIGN KEY(tenant_id,application_id,message_id,part_id) REFERENCES hr_mail_part(tenant_id,application_id,message_id,id);
 END IF;
END $$;
