-- Additive migration. Completed tasks and attempts remain queryable; no history is deleted.
ALTER TABLE hr_agent ADD COLUMN IF NOT EXISTS concurrency_limit int NOT NULL DEFAULT 1 CHECK (concurrency_limit BETWEEN 1 AND 32);
ALTER TABLE hr_agent ADD COLUMN IF NOT EXISTS capacity_revision int NOT NULL DEFAULT 1;
ALTER TABLE hr_agent_step_execution ADD COLUMN IF NOT EXISTS idempotency_key varchar(200);
CREATE UNIQUE INDEX IF NOT EXISTS hr_agent_call_key_unique ON hr_agent_step_execution(tenant_id,application_id,idempotency_key) WHERE idempotency_key IS NOT NULL;

CREATE TABLE IF NOT EXISTS hr_agent_task (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 call_id bigint NOT NULL, agent_id bigint NOT NULL, model_id bigint NOT NULL,
 state varchar(20) NOT NULL DEFAULT 'queued' CHECK(state IN ('queued','running','completed')),
 outcome varchar(30), request_body jsonb NOT NULL, model_snapshot jsonb NOT NULL, preview boolean NOT NULL DEFAULT false,
 result jsonb, reconciliation jsonb, error_message varchar(400), available_at timestamp NOT NULL, lease_until timestamp,
 execution_token varchar(64), finished_at timestamp, revision int NOT NULL DEFAULT 1, retry_of bigint,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,call_id), UNIQUE(tenant_id,application_id,id),
 FOREIGN KEY(call_id) REFERENCES hr_agent_step_execution(id),
 FOREIGN KEY(tenant_id,application_id,agent_id) REFERENCES hr_agent(tenant_id,application_id,id),
 FOREIGN KEY(tenant_id,application_id,model_id) REFERENCES hr_llm_model(tenant_id,application_id,id),
 FOREIGN KEY(retry_of) REFERENCES hr_agent_task(id),
 CHECK ((state='completed') = (finished_at IS NOT NULL))
);
CREATE INDEX IF NOT EXISTS hr_agent_queue_idx ON hr_agent_task(tenant_id,application_id,agent_id,available_at,id) WHERE state='queued';
CREATE INDEX IF NOT EXISTS hr_agent_task_due_idx ON hr_agent_task(tenant_id,application_id,lease_until) WHERE state='running';

CREATE TABLE IF NOT EXISTS hr_ai_capacity_lease (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 task_id bigint, agent_id bigint, model_id bigint NOT NULL, execution_token varchar(64) NOT NULL,
 state varchar(20) NOT NULL CHECK(state IN ('running','completed')), lease_until timestamp NOT NULL, finished_at timestamp,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,execution_token),
 FOREIGN KEY(task_id) REFERENCES hr_agent_task(id)
);
CREATE INDEX IF NOT EXISTS hr_ai_model_capacity_idx ON hr_ai_capacity_lease(tenant_id,application_id,model_id) WHERE state='running';
CREATE INDEX IF NOT EXISTS hr_ai_agent_capacity_idx ON hr_ai_capacity_lease(tenant_id,application_id,agent_id) WHERE state='running';

-- Durable orchestration for multi-probe agent tests and publishing; it never holds a model slot.
CREATE TABLE IF NOT EXISTS hr_agent_operation (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 agent_id bigint NOT NULL, action varchar(20) NOT NULL CHECK(action IN ('test','publish')),
 request_key varchar(100) NOT NULL, input jsonb NOT NULL, state varchar(20) NOT NULL DEFAULT 'queued',
 result jsonb, error_message varchar(400), execution_token varchar(64), lease_until timestamp, finished_at timestamp,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,request_key),
 FOREIGN KEY(tenant_id,application_id,agent_id) REFERENCES hr_agent(tenant_id,application_id,id)
);
CREATE INDEX IF NOT EXISTS hr_agent_operation_active_idx ON hr_agent_operation(tenant_id,application_id,state,found_time) WHERE state IN ('queued','running');

ALTER TABLE hr_agent_version ADD COLUMN IF NOT EXISTS operation_id bigint;
CREATE UNIQUE INDEX IF NOT EXISTS hr_agent_publish_operation_unique ON hr_agent_version(tenant_id,application_id,operation_id) WHERE operation_id IS NOT NULL;

-- Synthetic tests use an explicit isolated dispatcher scope on the shared development DB.
-- Normal instances default to the same scope; capacity accounting remains global per agent/model.
ALTER TABLE hr_agent_task ADD COLUMN IF NOT EXISTS worker_scope varchar(100) NOT NULL DEFAULT 'hr';
ALTER TABLE hr_agent_operation ADD COLUMN IF NOT EXISTS worker_scope varchar(100) NOT NULL DEFAULT 'hr';
CREATE INDEX IF NOT EXISTS hr_agent_task_scope_queue_idx ON hr_agent_task(tenant_id,application_id,worker_scope,agent_id,available_at,id) WHERE state='queued';
