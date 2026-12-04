ALTER TABLE hr_appointment ADD COLUMN IF NOT EXISTS organizer_employee_id bigint;
ALTER TABLE hr_appointment ADD COLUMN IF NOT EXISTS participant_revision integer NOT NULL DEFAULT 1;
ALTER TABLE hr_appointment ADD COLUMN IF NOT EXISTS evaluation_roster jsonb;
ALTER TABLE hr_appointment ADD COLUMN IF NOT EXISTS evaluation_frozen_at timestamp;
ALTER TABLE hr_appointment_participant ADD COLUMN IF NOT EXISTS assignment_state varchar(20) NOT NULL DEFAULT 'active' CHECK(assignment_state IN ('active','transferred'));
ALTER TABLE hr_appointment_participant ADD COLUMN IF NOT EXISTS source_invitation_id bigint;
ALTER TABLE hr_appointment_participant ADD COLUMN IF NOT EXISTS transferred_at timestamp;
CREATE INDEX IF NOT EXISTS hr_participant_employee_tasks ON hr_appointment_participant(tenant_id,application_id,participant_id,appointment_id) WHERE kind='employee';
ALTER TABLE hr_calendar_sync ADD COLUMN IF NOT EXISTS desired_participant_revision integer NOT NULL DEFAULT 1;
ALTER TABLE hr_calendar_sync ADD COLUMN IF NOT EXISTS synced_participant_revision integer;
CREATE TABLE IF NOT EXISTS hr_interview_participant_invitation (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 appointment_id bigint NOT NULL REFERENCES hr_appointment(id), application_record_id bigint NOT NULL REFERENCES hr_application(id),
 kind varchar(12) NOT NULL CHECK(kind IN ('transfer','add')), sender_id bigint NOT NULL,
 recipient_id bigint NOT NULL, interviewer_id bigint NOT NULL REFERENCES hr_interviewer(id),
 state varchar(20) NOT NULL DEFAULT 'pending' CHECK(state IN ('pending','accepted','declined','withdrawn','expired')),
 revision integer NOT NULL DEFAULT 1, expires_at timestamp NOT NULL, responded_at timestamp,
 request_id varchar(80) NOT NULL, request_body jsonb NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,sender_id,request_id,recipient_id)
);
CREATE UNIQUE INDEX IF NOT EXISTS hr_participant_pending_recipient ON hr_interview_participant_invitation(tenant_id,application_id,appointment_id,recipient_id) WHERE state='pending';
CREATE UNIQUE INDEX IF NOT EXISTS hr_participant_pending_transfer ON hr_interview_participant_invitation(tenant_id,application_id,appointment_id,sender_id) WHERE state='pending' AND kind='transfer';
CREATE INDEX IF NOT EXISTS hr_participant_invitation_expiry ON hr_interview_participant_invitation(tenant_id,application_id,state,expires_at);
CREATE TABLE IF NOT EXISTS hr_interview_evaluation_summary (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 appointment_id bigint NOT NULL REFERENCES hr_appointment(id), evaluation_roster jsonb NOT NULL,
 score numeric(5,2), conclusion varchar(20), state varchar(30) NOT NULL CHECK(state IN ('collecting','awaiting_conclusion','published')),
 revision integer NOT NULL DEFAULT 1, confirmed_by bigint, confirmed_at timestamp, reason varchar(2000),
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,appointment_id)
);
ALTER TABLE hr_interview_result DROP CONSTRAINT IF EXISTS hr_interview_result_source_type_check;
ALTER TABLE hr_interview_result ADD CONSTRAINT hr_interview_result_source_type_check CHECK(source_type IN ('evaluation','ai','team_evaluation'));
-- A proposal's founder is the arranger; its updater may be a candidate or interviewer.
UPDATE hr_appointment a SET organizer_employee_id=p.founder
 FROM hr_schedule_proposal p WHERE a.proposal_id=p.id AND a.tenant_id=p.tenant_id AND a.application_id=p.application_id
 AND a.organizer_employee_id IS NULL AND p.founder>0;

-- This is an employee-task view only; the HR/candidate schedule inventory remains unchanged.
-- participant_invitation is 22 characters; both branches must preserve the full discriminator.
CREATE OR REPLACE VIEW hr_interview_task_schedule AS
 SELECT id,tenant_id,application_id,application_record_id,candidate_id,round_no,mode,state,revision,start_at,end_at,meeting_state,meeting_mode,interview_id,proposal_id,found_time,update_time,record_kind::varchar(32) as record_kind
 FROM hr_interview_schedule
 UNION ALL
 SELECT v.id,v.tenant_id,v.application_id,v.application_record_id,a.candidate_id,a.round_no,a.mode,v.state,v.revision,a.start_at,a.end_at,a.meeting_state,a.meeting_mode,a.interview_id,a.proposal_id,v.found_time,v.update_time,'participant_invitation'::varchar(32)
 FROM hr_interview_participant_invitation v JOIN hr_appointment a ON a.id=v.appointment_id AND a.tenant_id=v.tenant_id AND a.application_id=v.application_id
 WHERE v.state<>'accepted';
