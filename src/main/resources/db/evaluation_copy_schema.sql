CREATE TABLE IF NOT EXISTS hr_evaluation_copy (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 evaluation_id bigint NOT NULL REFERENCES hr_evaluation(id),
 application_record_id bigint NOT NULL REFERENCES hr_application(id),
 recipient_id bigint NOT NULL, recipient_name varchar(200) NOT NULL, read_at timestamp,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,evaluation_id,recipient_id)
);
CREATE INDEX IF NOT EXISTS hr_evaluation_copy_recipient_idx ON hr_evaluation_copy(tenant_id,application_id,recipient_id,id);
