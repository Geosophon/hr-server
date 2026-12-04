CREATE TABLE IF NOT EXISTS hr_screening_evolution_config (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 agent_id bigint NOT NULL, snapshot jsonb NOT NULL, revision int NOT NULL DEFAULT 1,
 next_due_at timestamp NOT NULL, watermark timestamp, history_at timestamp,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,agent_id), UNIQUE(tenant_id,application_id,id),
 FOREIGN KEY(tenant_id,application_id,agent_id) REFERENCES hr_agent(tenant_id,application_id,id)
);
CREATE TABLE IF NOT EXISTS hr_screening_evolution_run (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 config_id bigint NOT NULL, agent_id bigint NOT NULL, request_key varchar(150) NOT NULL,
 kind varchar(20) NOT NULL DEFAULT 'evolve' CHECK(kind IN ('evolve','restore','monitor')),
 state varchar(30) NOT NULL, phase varchar(30) NOT NULL DEFAULT 'collecting',
 snapshot jsonb NOT NULL, report jsonb NOT NULL DEFAULT '{}', result jsonb NOT NULL DEFAULT '{}',
 candidate_prompt text, published_version_id bigint, restored_from_version_id bigint,
 cursor_at timestamp NOT NULL, cursor_id bigint NOT NULL DEFAULT 0, cutoff_at timestamp NOT NULL,
 available_at timestamp NOT NULL, lease_until timestamp, execution_token varchar(64),
 calls_used int NOT NULL DEFAULT 0 CHECK(calls_used>=0), error_message varchar(1000),
 finished_at timestamp, revision int NOT NULL DEFAULT 1,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,agent_id,request_key), UNIQUE(tenant_id,application_id,id),
 FOREIGN KEY(tenant_id,application_id,config_id) REFERENCES hr_screening_evolution_config(tenant_id,application_id,id),
 FOREIGN KEY(tenant_id,application_id,agent_id) REFERENCES hr_agent(tenant_id,application_id,id)
);
CREATE UNIQUE INDEX IF NOT EXISTS hr_evolution_active_agent ON hr_screening_evolution_run(tenant_id,application_id,agent_id)
 WHERE state IN ('collecting','analysing','validating','publishing','waiting_window');
CREATE INDEX IF NOT EXISTS hr_evolution_run_due ON hr_screening_evolution_run(tenant_id,application_id,state,available_at);
CREATE TABLE IF NOT EXISTS hr_screening_evolution_case (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 agent_id bigint NOT NULL, candidate_id bigint NOT NULL, application_record_id bigint NOT NULL,
 result_id bigint NOT NULL, screen_execution_id bigint, job_id bigint, snapshot jsonb NOT NULL,
 fingerprint varchar(64) NOT NULL, training_used boolean NOT NULL DEFAULT false,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,agent_id,result_id), UNIQUE(tenant_id,application_id,id),
 FOREIGN KEY(tenant_id,application_id,agent_id) REFERENCES hr_agent(tenant_id,application_id,id)
);
CREATE INDEX IF NOT EXISTS hr_evolution_case_pool ON hr_screening_evolution_case(tenant_id,application_id,agent_id,job_id,candidate_id);
CREATE TABLE IF NOT EXISTS hr_screening_evolution_run_case (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 run_id bigint NOT NULL, case_id bigint NOT NULL, candidate_id bigint NOT NULL,
 role varchar(20) NOT NULL CHECK(role IN ('training','low','high','negative','outside')),
 snapshot jsonb NOT NULL, fingerprint varchar(64) NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,run_id,candidate_id), UNIQUE(tenant_id,application_id,id),
 FOREIGN KEY(tenant_id,application_id,run_id) REFERENCES hr_screening_evolution_run(tenant_id,application_id,id),
 FOREIGN KEY(tenant_id,application_id,case_id) REFERENCES hr_screening_evolution_case(tenant_id,application_id,id)
);
CREATE TABLE IF NOT EXISTS hr_screening_evolution_probe (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 run_id bigint NOT NULL, step_key varchar(180) NOT NULL, case_id bigint,
 model_id bigint NOT NULL, variant varchar(20) NOT NULL, repetition int NOT NULL DEFAULT 0,
 call_id bigint, state varchar(30) NOT NULL DEFAULT 'pending', input jsonb NOT NULL, prompt text NOT NULL,
 output jsonb, error_message varchar(1000), attempt int NOT NULL DEFAULT 1,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,run_id,step_key,attempt), UNIQUE(tenant_id,application_id,id),
 FOREIGN KEY(tenant_id,application_id,run_id) REFERENCES hr_screening_evolution_run(tenant_id,application_id,id),
 FOREIGN KEY(tenant_id,application_id,model_id) REFERENCES hr_llm_model(tenant_id,application_id,id)
);
ALTER TABLE hr_agent_task ADD COLUMN IF NOT EXISTS execute_before timestamp;
ALTER TABLE hr_agent_version ADD COLUMN IF NOT EXISTS evolution_run_id bigint;
ALTER TABLE hr_agent_version ADD COLUMN IF NOT EXISTS restored_from_version_id bigint;
CREATE UNIQUE INDEX IF NOT EXISTS hr_evolution_version_once ON hr_agent_version(tenant_id,application_id,evolution_run_id)
 WHERE evolution_run_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS hr_evolution_result_scan ON hr_interview_result(tenant_id,application_id,submitted_at,id);
