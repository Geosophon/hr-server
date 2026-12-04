CREATE TABLE IF NOT EXISTS hr_schedule_proposal (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 application_record_id bigint NOT NULL REFERENCES hr_application(id), interviewer_id bigint NOT NULL,
 round_no int NOT NULL CHECK(round_no IN (1,2)), mode varchar(12) NOT NULL DEFAULT 'human' CHECK(mode='human'),
 parent_appointment_id bigint REFERENCES hr_appointment(id), final_appointment_id bigint REFERENCES hr_appointment(id), chosen_option_id bigint,
 source_revision int NOT NULL, interviewer_revision int NOT NULL, duration_minutes int NOT NULL, category_id bigint,
 range_start timestamp NOT NULL, range_end timestamp NOT NULL, expires_at timestamp NOT NULL,
 state varchar(30) NOT NULL CHECK(state IN ('awaiting_interviewer','awaiting_candidate','booked','declined','expired','cancelled')),
 revision int NOT NULL DEFAULT 1, staff_confirmed_at timestamp, candidate_confirmed_at timestamp, reason varchar(1000) NOT NULL DEFAULT '',
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,id), FOREIGN KEY(tenant_id,application_id,interviewer_id) REFERENCES hr_interviewer(tenant_id,application_id,id)
);
CREATE UNIQUE INDEX IF NOT EXISTS hr_schedule_proposal_active_idx ON hr_schedule_proposal(tenant_id,application_id,application_record_id) WHERE state IN ('awaiting_interviewer','awaiting_candidate');
CREATE TABLE IF NOT EXISTS hr_schedule_option (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 proposal_id bigint NOT NULL, start_at timestamp NOT NULL, end_at timestamp NOT NULL,
 staff_state varchar(12) NOT NULL DEFAULT 'offered' CHECK(staff_state IN ('offered','accepted','rejected')),
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,proposal_id,start_at,end_at),
 FOREIGN KEY(tenant_id,application_id,proposal_id) REFERENCES hr_schedule_proposal(tenant_id,application_id,id)
);
ALTER TABLE hr_appointment ADD COLUMN IF NOT EXISTS mode varchar(12) NOT NULL DEFAULT 'digital' CHECK(mode IN ('digital','human'));
ALTER TABLE hr_appointment ADD COLUMN IF NOT EXISTS interviewer_id bigint REFERENCES hr_interviewer(id);
ALTER TABLE hr_appointment ADD COLUMN IF NOT EXISTS proposal_id bigint REFERENCES hr_schedule_proposal(id);
ALTER TABLE hr_interview ADD COLUMN IF NOT EXISTS mode varchar(12) NOT NULL DEFAULT 'digital' CHECK(mode IN ('digital','human'));
ALTER TABLE hr_notification_task ADD COLUMN IF NOT EXISTS proposal_id bigint REFERENCES hr_schedule_proposal(id);
ALTER TABLE hr_notification_task ADD COLUMN IF NOT EXISTS proposal_revision int;
