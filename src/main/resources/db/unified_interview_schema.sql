ALTER TABLE hr_application ADD COLUMN IF NOT EXISTS current_round_no int CHECK(current_round_no>0);
ALTER TABLE hr_appointment ADD COLUMN IF NOT EXISTS meeting_invitation varchar(10000);
ALTER TABLE hr_application ADD COLUMN IF NOT EXISTS current_appointment_id bigint REFERENCES hr_appointment(id);
ALTER TABLE hr_application ADD COLUMN IF NOT EXISTS latest_interview_result_id bigint;
CREATE TABLE IF NOT EXISTS hr_interview_result (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 application_record_id bigint NOT NULL REFERENCES hr_application(id), appointment_id bigint NOT NULL REFERENCES hr_appointment(id),
 interview_id bigint REFERENCES hr_interview(id), round_no int NOT NULL CHECK(round_no>0), mode varchar(12) NOT NULL CHECK(mode IN ('human','digital')),
 source_type varchar(20) NOT NULL CHECK(source_type IN ('evaluation','ai')), source_id bigint NOT NULL,
 content varchar(12000) NOT NULL, score numeric(5,2) CHECK(score BETWEEN 0 AND 100), conclusion varchar(20) NOT NULL CHECK(conclusion IN ('pass','reject','next_round','reserve')),
 submitted_at timestamp NOT NULL, revision int NOT NULL DEFAULT 1,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,appointment_id), UNIQUE(tenant_id,application_id,source_type,source_id)
);
CREATE INDEX IF NOT EXISTS hr_interview_result_application_idx ON hr_interview_result(tenant_id,application_id,application_record_id,round_no);
DO $$ BEGIN
 IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname='hr_application_latest_result_fk' AND conrelid='hr_application'::regclass) THEN
 ALTER TABLE hr_application ADD CONSTRAINT hr_application_latest_result_fk FOREIGN KEY(latest_interview_result_id) REFERENCES hr_interview_result(id);
 END IF;
END $$;
ALTER TABLE hr_schedule_proposal DROP CONSTRAINT IF EXISTS hr_schedule_proposal_round_no_check;
ALTER TABLE hr_schedule_proposal ADD CONSTRAINT hr_schedule_proposal_round_no_check CHECK(round_no>0);
ALTER TABLE hr_schedule_proposal DROP CONSTRAINT IF EXISTS hr_schedule_proposal_mode_check;
ALTER TABLE hr_schedule_proposal ADD CONSTRAINT hr_schedule_proposal_mode_check CHECK(mode IN ('human','digital'));
ALTER TABLE hr_schedule_proposal ALTER COLUMN interviewer_id DROP NOT NULL;
ALTER TABLE hr_schedule_proposal ALTER COLUMN interviewer_revision DROP NOT NULL;
ALTER TABLE hr_appointment ADD COLUMN IF NOT EXISTS meeting_mode varchar(12);
ALTER TABLE hr_appointment ADD COLUMN IF NOT EXISTS external_meeting_id varchar(200);
CREATE TABLE IF NOT EXISTS hr_meeting_task (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 appointment_id bigint NOT NULL REFERENCES hr_appointment(id), appointment_revision int NOT NULL,
 operation varchar(20) NOT NULL DEFAULT 'create', state varchar(20) NOT NULL, revision int NOT NULL DEFAULT 1,
 external_meeting_id varchar(200), meeting_url varchar(1000), request_marker varchar(100) NOT NULL,
 attempts int NOT NULL DEFAULT 0, lease_until timestamp, error_message varchar(500),
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,appointment_id,appointment_revision,operation)
);

-- Read-only schedule inventory: pending proposals stay visible before a formal appointment exists.
CREATE OR REPLACE VIEW hr_interview_schedule AS
 SELECT a.id,a.tenant_id,a.application_id,a.application_record_id,a.candidate_id,a.round_no,a.mode,a.state,a.revision,
 a.start_at,a.end_at,a.meeting_state,a.meeting_mode,a.interview_id,a.proposal_id,a.found_time,a.update_time,'appointment'::varchar(20) AS record_kind
 FROM hr_appointment a
 UNION ALL
 SELECT p.id,p.tenant_id,p.application_id,p.application_record_id,a.candidate_id,p.round_no,p.mode,p.state,p.revision,
 p.range_start AS start_at,p.range_end AS end_at,'unprepared'::varchar(30) AS meeting_state,NULL::varchar(12) AS meeting_mode,
 NULL::bigint AS interview_id,p.id AS proposal_id,p.found_time,p.update_time,'proposal'::varchar(20) AS record_kind
 FROM hr_schedule_proposal p JOIN hr_application a ON a.id=p.application_record_id AND a.tenant_id=p.tenant_id AND a.application_id=p.application_id
 WHERE p.final_appointment_id IS NULL;
