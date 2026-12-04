-- One-time recruitment tables; run as hr, UTC timestamp convention.

CREATE TABLE IF NOT EXISTS hr_candidate (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 phone varchar(11) NOT NULL, name varchar(80) NOT NULL DEFAULT '', profile jsonb NOT NULL DEFAULT '{}', revision int NOT NULL DEFAULT 1, status varchar(20) NOT NULL DEFAULT 'active', UNIQUE(tenant_id,application_id,phone),
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('candidate','employee','system','provider'))
);

CREATE TABLE IF NOT EXISTS hr_candidate_session (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 candidate_id bigint NOT NULL REFERENCES hr_candidate(id), token_hash char(64) NOT NULL UNIQUE, csrf_hash char(64) NOT NULL, expires_at timestamp NOT NULL, revoked_at timestamp,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('candidate','employee','system','provider'))
);

CREATE TABLE IF NOT EXISTS hr_otp_challenge (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 phone varchar(11) NOT NULL, nonce varchar(64) NOT NULL, code_hash char(64) NOT NULL, expires_at timestamp NOT NULL, attempts int NOT NULL CHECK(attempts BETWEEN 0 AND 5), consumed boolean NOT NULL, delivery_state varchar(32) NOT NULL, ip_hash char(64) NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('candidate','employee','system','provider'))
);

CREATE TABLE IF NOT EXISTS hr_consent (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 candidate_id bigint NOT NULL REFERENCES hr_candidate(id), policy_id bigint NOT NULL, purpose varchar(40) NOT NULL, accepted boolean NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('candidate','employee','system','provider'))
);

CREATE TABLE IF NOT EXISTS hr_recruitment_policy (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 kind varchar(40) NOT NULL, job_id bigint REFERENCES hr_job(id), status varchar(20) NOT NULL, revision int NOT NULL DEFAULT 1, version_no int NOT NULL DEFAULT 0, snapshot jsonb NOT NULL, development_only boolean NOT NULL DEFAULT true, published_at timestamp,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('candidate','employee','system','provider'))
);

CREATE TABLE IF NOT EXISTS hr_asset_ticket (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 candidate_id bigint NOT NULL REFERENCES hr_candidate(id), asset_id bigint, token_hash char(64) NOT NULL UNIQUE, kind varchar(20) NOT NULL, metadata jsonb NOT NULL, expires_at timestamp NOT NULL, used_at timestamp,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('candidate','employee','system','provider'))
);

CREATE TABLE IF NOT EXISTS hr_asset (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 candidate_id bigint NOT NULL REFERENCES hr_candidate(id), interview_id bigint, kind varchar(20) NOT NULL, file_name varchar(180) NOT NULL, storage_key varchar(80) NOT NULL, mime_type varchar(100) NOT NULL, byte_size bigint NOT NULL, sha256 char(64) NOT NULL, status varchar(20) NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('candidate','employee','system','provider'))
);

CREATE TABLE IF NOT EXISTS hr_resume_version (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 candidate_id bigint NOT NULL REFERENCES hr_candidate(id), asset_id bigint NOT NULL REFERENCES hr_asset(id), version_no int NOT NULL, profile jsonb NOT NULL, resume_text text NOT NULL DEFAULT '', confirmed boolean NOT NULL, UNIQUE(candidate_id,version_no),
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('candidate','employee','system','provider'))
);

CREATE TABLE IF NOT EXISTS hr_application (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 candidate_id bigint NOT NULL REFERENCES hr_candidate(id), job_id bigint NOT NULL REFERENCES hr_job(id), job_version_id bigint NOT NULL REFERENCES hr_job_version(id), resume_version_id bigint NOT NULL REFERENCES hr_resume_version(id), policy_id bigint REFERENCES hr_recruitment_policy(id), state varchar(40) NOT NULL, archived boolean NOT NULL DEFAULT false, revision int NOT NULL DEFAULT 1, idempotency_key varchar(80) NOT NULL, snapshot jsonb NOT NULL, UNIQUE(tenant_id,application_id,candidate_id,idempotency_key),
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('candidate','employee','system','provider'))
);

CREATE TABLE IF NOT EXISTS hr_application_event (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 application_record_id bigint NOT NULL REFERENCES hr_application(id), event_type varchar(60) NOT NULL, from_state varchar(40), to_state varchar(40), reason varchar(2000) NOT NULL DEFAULT '', payload jsonb NOT NULL DEFAULT '{}',
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('candidate','employee','system','provider'))
);

CREATE TABLE IF NOT EXISTS hr_ai_execution (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 application_record_id bigint REFERENCES hr_application(id), interview_id bigint, kind varchar(30) NOT NULL, state varchar(30) NOT NULL, idempotency_key varchar(150) NOT NULL UNIQUE, source_revision int NOT NULL, payload jsonb NOT NULL, report jsonb, error_code varchar(80), error_message varchar(300), attempts int NOT NULL DEFAULT 0, available_at timestamp NOT NULL, lease_until timestamp,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('candidate','employee','system','provider'))
);

CREATE TABLE IF NOT EXISTS hr_interview (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 application_record_id bigint NOT NULL REFERENCES hr_application(id), candidate_id bigint NOT NULL REFERENCES hr_candidate(id), round_no int NOT NULL DEFAULT 1, state varchar(40) NOT NULL, revision int NOT NULL DEFAULT 1, questions jsonb NOT NULL DEFAULT '[]', rubric jsonb NOT NULL DEFAULT '{}', quality jsonb NOT NULL DEFAULT '{}', lease_hash char(64), lease_until timestamp, last_seq int NOT NULL DEFAULT 0, expected_seq int, started_at timestamp, ended_at timestamp, test_only boolean NOT NULL DEFAULT false,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('candidate','employee','system','provider'))
);

CREATE TABLE IF NOT EXISTS hr_transcript (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 interview_id bigint NOT NULL REFERENCES hr_interview(id), event_id varchar(100) NOT NULL, sequence_no int NOT NULL, revision int NOT NULL DEFAULT 1, speaker varchar(30) NOT NULL, content text NOT NULL, start_ms bigint NOT NULL, end_ms bigint NOT NULL, is_final boolean NOT NULL, UNIQUE(interview_id,event_id), UNIQUE(interview_id,sequence_no),
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('candidate','employee','system','provider'))
);

CREATE TABLE IF NOT EXISTS hr_availability (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 job_id bigint REFERENCES hr_job(id), purpose varchar(20) NOT NULL, employee_id bigint NOT NULL, start_at timestamp NOT NULL, end_at timestamp NOT NULL, state varchar(20) NOT NULL DEFAULT 'open', CHECK(end_at>start_at),
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('candidate','employee','system','provider'))
);

CREATE TABLE IF NOT EXISTS hr_appointment (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 application_record_id bigint NOT NULL REFERENCES hr_application(id), candidate_id bigint NOT NULL REFERENCES hr_candidate(id), round_no int NOT NULL, interview_id bigint REFERENCES hr_interview(id), parent_appointment_id bigint REFERENCES hr_appointment(id), start_at timestamp NOT NULL, end_at timestamp NOT NULL, buffer_minutes int NOT NULL DEFAULT 0, expires_at timestamp NOT NULL, state varchar(30) NOT NULL, revision int NOT NULL DEFAULT 1, meeting_url varchar(1000), meeting_state varchar(30) NOT NULL DEFAULT 'unprepared', note varchar(1000) NOT NULL DEFAULT '', CHECK(end_at>start_at),
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('candidate','employee','system','provider'))
);

CREATE TABLE IF NOT EXISTS hr_appointment_participant (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 appointment_id bigint NOT NULL REFERENCES hr_appointment(id), kind varchar(20) NOT NULL, participant_id bigint NOT NULL, confirmed boolean NOT NULL DEFAULT false, confirmed_at timestamp, UNIQUE(appointment_id,kind,participant_id),
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('candidate','employee','system','provider'))
);

CREATE TABLE IF NOT EXISTS hr_notification_task (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 application_record_id bigint REFERENCES hr_application(id), appointment_id bigint REFERENCES hr_appointment(id), appointment_revision int, event_type varchar(60) NOT NULL, recipient_kind varchar(20) NOT NULL, recipient_id bigint NOT NULL, channel varchar(20) NOT NULL, state varchar(30) NOT NULL, dedupe_key varchar(200) NOT NULL UNIQUE, payload jsonb NOT NULL, available_at timestamp NOT NULL, lease_until timestamp, attempts int NOT NULL DEFAULT 0, error_code varchar(80), error_message varchar(300), accepted_at timestamp, delivered_at timestamp, read_at timestamp,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('candidate','employee','system','provider'))
);

CREATE TABLE IF NOT EXISTS hr_evaluation (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 appointment_id bigint NOT NULL REFERENCES hr_appointment(id), application_record_id bigint NOT NULL REFERENCES hr_application(id), employee_id bigint NOT NULL, evaluation_details jsonb, score numeric(5,2), recommendation varchar(20), content varchar(10000) NOT NULL DEFAULT '', state varchar(20) NOT NULL DEFAULT 'draft', revision int NOT NULL DEFAULT 1, submitted_at timestamp, UNIQUE(appointment_id,employee_id),
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('candidate','employee','system','provider'))
);

CREATE TABLE IF NOT EXISTS hr_hiring_decision (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 application_record_id bigint NOT NULL REFERENCES hr_application(id), decision varchar(20) NOT NULL, reason varchar(2000) NOT NULL, source_revision int NOT NULL, published boolean NOT NULL, UNIQUE(application_record_id),
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('candidate','employee','system','provider'))
);

CREATE TABLE IF NOT EXISTS hr_audit (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 entity_type varchar(40) NOT NULL, entity_id bigint, operation varchar(80) NOT NULL, reason varchar(1000) NOT NULL DEFAULT '', metadata jsonb NOT NULL DEFAULT '{}',
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('candidate','employee','system','provider'))
);

CREATE UNIQUE INDEX IF NOT EXISTS hr_application_active_unique ON hr_application(tenant_id,application_id,candidate_id,job_id) WHERE state NOT IN ('withdrawn','closed','hired','not_hired');

CREATE UNIQUE INDEX IF NOT EXISTS hr_policy_version_unique ON hr_recruitment_policy(tenant_id,application_id,kind,coalesce(job_id,0),version_no) WHERE status='published';

CREATE INDEX IF NOT EXISTS hr_session_lookup_idx ON hr_candidate_session(token_hash,expires_at) WHERE revoked_at IS NULL;

CREATE INDEX IF NOT EXISTS hr_otp_phone_time_idx ON hr_otp_challenge(tenant_id,application_id,phone,found_time DESC);

CREATE INDEX IF NOT EXISTS hr_otp_ip_time_idx ON hr_otp_challenge(ip_hash,found_time);

CREATE INDEX IF NOT EXISTS hr_application_scope_state_idx ON hr_application(tenant_id,application_id,state,update_time DESC);

CREATE INDEX IF NOT EXISTS hr_appointment_interval_idx ON hr_appointment(tenant_id,application_id,state,start_at,end_at);

CREATE INDEX IF NOT EXISTS hr_participant_lookup_idx ON hr_appointment_participant(kind,participant_id,appointment_id);

CREATE INDEX IF NOT EXISTS hr_task_due_idx ON hr_notification_task(state,available_at,lease_until);

CREATE INDEX IF NOT EXISTS hr_ai_due_idx ON hr_ai_execution(state,available_at,lease_until);

CREATE UNIQUE INDEX IF NOT EXISTS hr_reschedule_one_pending ON hr_appointment(parent_appointment_id) WHERE state='proposed' AND parent_appointment_id IS NOT NULL;

ALTER TABLE hr_transcript ADD COLUMN IF NOT EXISTS source varchar(30) NOT NULL DEFAULT 'client_text';
ALTER TABLE hr_consent ADD COLUMN IF NOT EXISTS interview_id bigint REFERENCES hr_interview(id);

CREATE TABLE IF NOT EXISTS hr_privacy_request (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 candidate_id bigint NOT NULL REFERENCES hr_candidate(id), request_type varchar(40) NOT NULL,
 reason varchar(2000) NOT NULL, state varchar(30) NOT NULL, response varchar(4000) NOT NULL DEFAULT '', revision int NOT NULL DEFAULT 1,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('candidate','employee','system','provider'))
);
CREATE UNIQUE INDEX IF NOT EXISTS hr_privacy_request_active ON hr_privacy_request(tenant_id,application_id,candidate_id,request_type) WHERE state IN ('pending','in_review');

ALTER TABLE hr_notification_task ADD COLUMN IF NOT EXISTS provider_message_id varchar(200);

ALTER TABLE hr_ai_execution ADD COLUMN IF NOT EXISTS provider_reference varchar(200);

-- Recoverable operator cleanup keeps application evidence and related history.
ALTER TABLE hr_application ADD COLUMN IF NOT EXISTS archived boolean NOT NULL DEFAULT false;
