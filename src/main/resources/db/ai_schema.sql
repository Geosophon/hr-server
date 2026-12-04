CREATE TABLE IF NOT EXISTS hr_llm_model (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 code varchar(64) NOT NULL, name varchar(120) NOT NULL, base_url varchar(500) NOT NULL, model_name varchar(200) NOT NULL,
 authentication varchar(12) NOT NULL CHECK(authentication IN ('bearer','none')), credential_ref varchar(64),
 status varchar(20) NOT NULL DEFAULT 'enabled' CHECK(status IN ('enabled','disabled')), revision int NOT NULL DEFAULT 1,
 max_input_chars int NOT NULL, max_output_tokens int NOT NULL, timeout_seconds int NOT NULL, concurrency_limit int NOT NULL,
 output_limit_parameter varchar(40) NOT NULL, response_format varchar(20) NOT NULL, instruction_role varchar(20) NOT NULL,
 last_test_state varchar(20) NOT NULL DEFAULT 'untested', last_test_at timestamp, last_test_error_code varchar(80),
 test_run_id varchar(64), test_lease_until timestamp, last_test_revision int,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('employee','system')),
 UNIQUE(tenant_id,application_id,code), UNIQUE(tenant_id,application_id,id)
);
CREATE TABLE IF NOT EXISTS hr_agent (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 code varchar(64) NOT NULL, name varchar(120) NOT NULL, kind varchar(30) NOT NULL,
 description varchar(1000) NOT NULL DEFAULT '', model_id bigint, prompt text NOT NULL, revision int NOT NULL DEFAULT 1,
 status varchar(20) NOT NULL DEFAULT 'draft' CHECK(status IN ('draft','published','disabled')),
 version_no int NOT NULL DEFAULT 0, current_version_id bigint, last_test_state varchar(20) NOT NULL DEFAULT 'untested',
 last_test_revision int, last_test_at timestamp, last_test_error_code varchar(80), test_run_id varchar(64), test_lease_until timestamp,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('employee','system')),
 UNIQUE(tenant_id,application_id,code), UNIQUE(tenant_id,application_id,id),
 FOREIGN KEY(tenant_id,application_id,model_id) REFERENCES hr_llm_model(tenant_id,application_id,id)
);
CREATE TABLE IF NOT EXISTS hr_agent_version (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 agent_id bigint NOT NULL, version_no int NOT NULL, kind varchar(30) NOT NULL, prompt text NOT NULL,
 model_id bigint NOT NULL, model_snapshot jsonb NOT NULL, contract_version varchar(30) NOT NULL DEFAULT 'hr-ai-v1', published_at timestamp NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('employee','system')),
 UNIQUE(tenant_id,application_id,agent_id,version_no), UNIQUE(tenant_id,application_id,id),
 FOREIGN KEY(tenant_id,application_id,agent_id) REFERENCES hr_agent(tenant_id,application_id,id),
 FOREIGN KEY(tenant_id,application_id,model_id) REFERENCES hr_llm_model(tenant_id,application_id,id)
);
CREATE TABLE IF NOT EXISTS hr_agent_step_execution (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 parent_execution_id bigint, agent_version_id bigint NOT NULL, kind varchar(30) NOT NULL, source_type varchar(30) NOT NULL,
 source_id bigint, source_revision int NOT NULL, state varchar(30) NOT NULL, attempt int NOT NULL DEFAULT 1,
 provider_reference varchar(200), output jsonb, usage jsonb, latency_ms bigint, error_code varchar(80),
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('employee','system','provider')),
 FOREIGN KEY(tenant_id,application_id,agent_version_id) REFERENCES hr_agent_version(tenant_id,application_id,id)
);
CREATE INDEX IF NOT EXISTS hr_agent_step_source_idx ON hr_agent_step_execution(tenant_id,application_id,source_type,source_id,found_time);
ALTER TABLE hr_agent ADD COLUMN IF NOT EXISTS published_revision int;
CREATE UNIQUE INDEX IF NOT EXISTS hr_agent_kind_unique ON hr_agent(tenant_id,application_id,kind);
CREATE UNIQUE INDEX IF NOT EXISTS hr_agent_step_attempt_unique ON hr_agent_step_execution(tenant_id,application_id,parent_execution_id,kind,attempt) WHERE parent_execution_id IS NOT NULL;
ALTER TABLE hr_llm_model ADD COLUMN IF NOT EXISTS pdf_input_mode varchar(12) NOT NULL DEFAULT 'text' CHECK(pdf_input_mode IN ('text','file'));
ALTER TABLE hr_llm_model ADD COLUMN IF NOT EXISTS image_input_enabled boolean NOT NULL DEFAULT false;
-- One shared call ledger for published business calls, draft validation and interactive debug.
ALTER TABLE hr_agent_step_execution ALTER COLUMN agent_version_id DROP NOT NULL;
ALTER TABLE hr_agent_step_execution ADD COLUMN IF NOT EXISTS agent_id bigint;
ALTER TABLE hr_agent_step_execution ADD COLUMN IF NOT EXISTS input jsonb;
ALTER TABLE hr_agent_step_execution ADD COLUMN IF NOT EXISTS prompt_snapshot text;
ALTER TABLE hr_agent_step_execution ADD COLUMN IF NOT EXISTS output_text text;
ALTER TABLE hr_agent_step_execution ADD COLUMN IF NOT EXISTS model_name varchar(200);
ALTER TABLE hr_agent_step_execution ADD COLUMN IF NOT EXISTS error_message varchar(400);
ALTER TABLE hr_agent_step_execution ADD COLUMN IF NOT EXISTS finished_at timestamp;
CREATE INDEX IF NOT EXISTS hr_agent_call_agent_idx ON hr_agent_step_execution(tenant_id,application_id,agent_id,found_time DESC);
ALTER TABLE hr_agent_step_execution ADD COLUMN IF NOT EXISTS stream_events jsonb NOT NULL DEFAULT '[]';
