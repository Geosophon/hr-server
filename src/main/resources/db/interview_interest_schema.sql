-- Additive only; wishes do not change application or appointment state.
CREATE TABLE IF NOT EXISTS hr_interview_interest (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 application_record_id bigint NOT NULL REFERENCES hr_application(id),
 screening_event_id bigint NOT NULL REFERENCES hr_application_event(id), employee_id bigint NOT NULL,
 interested boolean NOT NULL DEFAULT true, revision int NOT NULL DEFAULT 1,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,application_record_id,screening_event_id,employee_id)
);
CREATE INDEX IF NOT EXISTS hr_interview_interest_active_idx
 ON hr_interview_interest(tenant_id,application_id,application_record_id,screening_event_id) WHERE interested=true;
