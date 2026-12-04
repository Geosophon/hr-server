CREATE TABLE IF NOT EXISTS hr_interview_question_workspace (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 source_kind varchar(20) NOT NULL CHECK(source_kind IN ('proposal','appointment')), source_id bigint NOT NULL,
 application_record_id bigint NOT NULL REFERENCES hr_application(id), appointment_id bigint REFERENCES hr_appointment(id),
 job_id bigint NOT NULL, job_title varchar(500) NOT NULL, job_version_id bigint,
 questions jsonb NOT NULL DEFAULT '[]', revision int NOT NULL DEFAULT 0,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,source_kind,source_id), UNIQUE(tenant_id,application_id,id)
);
CREATE INDEX IF NOT EXISTS hr_question_workspace_appointment ON hr_interview_question_workspace(tenant_id,application_id,appointment_id);
CREATE TABLE IF NOT EXISTS hr_interview_question_draft (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 workspace_id bigint NOT NULL, employee_id bigint NOT NULL, revision int NOT NULL DEFAULT 1,
 draft_data jsonb NOT NULL DEFAULT '{}', current_call_id bigint REFERENCES hr_agent_step_execution(id),
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,workspace_id,employee_id), UNIQUE(tenant_id,application_id,id),
 FOREIGN KEY(tenant_id,application_id,workspace_id) REFERENCES hr_interview_question_workspace(tenant_id,application_id,id)
);
CREATE TABLE IF NOT EXISTS hr_interview_question_bank (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 job_id bigint NOT NULL, job_title varchar(500) NOT NULL, job_version_id bigint,
 text varchar(4000) NOT NULL, reference text NOT NULL, dimension varchar(30) NOT NULL,
 difficulty varchar(12) NOT NULL, seconds int NOT NULL CHECK(seconds BETWEEN 30 AND 1800), fingerprint varchar(64) NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,job_id,fingerprint), UNIQUE(tenant_id,application_id,id)
);
CREATE INDEX IF NOT EXISTS hr_question_bank_query ON hr_interview_question_bank(tenant_id,application_id,job_id,difficulty,dimension);
CREATE INDEX IF NOT EXISTS hr_question_bank_time ON hr_interview_question_bank(tenant_id,application_id,found_time DESC,id DESC);
CREATE TABLE IF NOT EXISTS hr_interview_question_revision (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 workspace_id bigint NOT NULL, revision int NOT NULL, request_key varchar(100) NOT NULL, input_hash varchar(64) NOT NULL,
 questions jsonb NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,workspace_id,revision), UNIQUE(tenant_id,application_id,workspace_id,founder,request_key),
 FOREIGN KEY(tenant_id,application_id,workspace_id) REFERENCES hr_interview_question_workspace(tenant_id,application_id,id)
);
CREATE TABLE IF NOT EXISTS hr_interview_question_batch (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 draft_id bigint NOT NULL, call_id bigint REFERENCES hr_agent_step_execution(id),
 request_key varchar(100) NOT NULL, input_hash varchar(64) NOT NULL, context_hash varchar(64) NOT NULL,
 input jsonb NOT NULL, output jsonb NOT NULL DEFAULT '{}',
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,draft_id,request_key), UNIQUE(call_id),
 FOREIGN KEY(tenant_id,application_id,draft_id) REFERENCES hr_interview_question_draft(tenant_id,application_id,id)
);
