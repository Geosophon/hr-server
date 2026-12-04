-- Additive RTC schema; existing meeting providers and data remain unchanged.
CREATE TABLE IF NOT EXISTS hr_rtc_session (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 appointment_id bigint NOT NULL REFERENCES hr_appointment(id), generation varchar(36) NOT NULL, room_name varchar(100) NOT NULL UNIQUE, state varchar(24) NOT NULL, revision int NOT NULL DEFAULT 1, host_id bigint NOT NULL, policy_id bigint NOT NULL, policy_snapshot jsonb NOT NULL, started_at timestamp, ended_at timestamp, cleanup_state varchar(20), transcription_state varchar(24) NOT NULL DEFAULT 'waiting', expires_at timestamp NOT NULL, UNIQUE(tenant_id,application_id,appointment_id,generation)
);
CREATE TABLE IF NOT EXISTS hr_rtc_participant (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 session_id bigint NOT NULL REFERENCES hr_rtc_session(id), participant_kind varchar(20) NOT NULL, participant_id bigint NOT NULL, identity varchar(100) NOT NULL UNIQUE, state varchar(20) NOT NULL DEFAULT 'waiting', device_hash varchar(64), device_generation int NOT NULL DEFAULT 0, accepted_policy_id bigint, notes text NOT NULL DEFAULT '', last_seen_at timestamp, UNIQUE(tenant_id,application_id,session_id,participant_kind,participant_id)
);
CREATE TABLE IF NOT EXISTS hr_rtc_presence (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 session_id bigint NOT NULL REFERENCES hr_rtc_session(id), participant_id bigint NOT NULL REFERENCES hr_rtc_participant(id), connection_sid varchar(100) NOT NULL UNIQUE, joined_at timestamp NOT NULL, left_at timestamp
);
CREATE TABLE IF NOT EXISTS hr_rtc_capture_task (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 session_id bigint NOT NULL REFERENCES hr_rtc_session(id), sequence_no int NOT NULL, state varchar(20) NOT NULL DEFAULT 'pending', due_at timestamp NOT NULL, expires_at timestamp NOT NULL, device_generation int, asset_id bigint REFERENCES hr_asset(id), UNIQUE(tenant_id,application_id,session_id,sequence_no)
);
CREATE TABLE IF NOT EXISTS hr_rtc_transcription_job (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 session_id bigint NOT NULL UNIQUE REFERENCES hr_rtc_session(id), state varchar(20) NOT NULL DEFAULT 'pending', worker_id varchar(100), fence int NOT NULL DEFAULT 0, lease_until timestamp, last_event_at timestamp, gap_count int NOT NULL DEFAULT 0, finished_at timestamp
);
CREATE TABLE IF NOT EXISTS hr_rtc_transcript_segment (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 session_id bigint NOT NULL REFERENCES hr_rtc_session(id), job_id bigint NOT NULL REFERENCES hr_rtc_transcription_job(id), participant_identity varchar(100) NOT NULL, speaker_kind varchar(20) NOT NULL, segment_key varchar(160) NOT NULL, revision int NOT NULL, start_ms bigint NOT NULL, end_ms bigint NOT NULL, content text NOT NULL, is_final boolean NOT NULL, cursor_no bigint NOT NULL, UNIQUE(tenant_id,application_id,job_id,participant_identity,segment_key)
);
CREATE TABLE IF NOT EXISTS hr_rtc_transcript_revision (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 session_id bigint NOT NULL REFERENCES hr_rtc_session(id), segment_id bigint NOT NULL REFERENCES hr_rtc_transcript_segment(id), content text NOT NULL, reason varchar(1000) NOT NULL, source_revision int NOT NULL
);
CREATE TABLE IF NOT EXISTS hr_rtc_event (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 event_key varchar(200) NOT NULL UNIQUE, session_id bigint REFERENCES hr_rtc_session(id), kind varchar(40) NOT NULL, payload jsonb NOT NULL DEFAULT '{}', expires_at timestamp NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS hr_rtc_session_active ON hr_rtc_session(tenant_id,application_id,appointment_id) WHERE state IN ('prepared','open','active');
CREATE INDEX IF NOT EXISTS hr_rtc_transcript_cursor ON hr_rtc_transcript_segment(tenant_id,application_id,session_id,cursor_no);
CREATE INDEX IF NOT EXISTS hr_rtc_capture_due ON hr_rtc_capture_task(session_id,state,due_at);
ALTER TABLE hr_consent ADD COLUMN IF NOT EXISTS rtc_session_id bigint REFERENCES hr_rtc_session(id);
ALTER TABLE hr_asset ADD COLUMN IF NOT EXISTS rtc_session_id bigint REFERENCES hr_rtc_session(id);
