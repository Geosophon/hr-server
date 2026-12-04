-- Additive migration: legacy single-model drafts/versions remain readable without rewriting them.
ALTER TABLE hr_agent ADD COLUMN IF NOT EXISTS model_ids jsonb NOT NULL DEFAULT '[]' CHECK(jsonb_typeof(model_ids)='array' AND jsonb_array_length(model_ids)<=16);
ALTER TABLE hr_agent ADD COLUMN IF NOT EXISTS model_cursor bigint NOT NULL DEFAULT 0 CHECK(model_cursor>=0);
ALTER TABLE hr_agent_version ADD COLUMN IF NOT EXISTS model_snapshots jsonb NOT NULL DEFAULT '[]' CHECK(jsonb_typeof(model_snapshots)='array' AND jsonb_array_length(model_snapshots)<=16);
CREATE TABLE IF NOT EXISTS hr_agent_model_selection (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 agent_id bigint NOT NULL, agent_version_id bigint, request_key varchar(200) NOT NULL,
 pool_signature varchar(64) NOT NULL, model_id bigint NOT NULL, model_snapshot jsonb NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('employee','system')),
 UNIQUE(tenant_id,application_id,request_key),
 FOREIGN KEY(tenant_id,application_id,agent_id) REFERENCES hr_agent(tenant_id,application_id,id),
 FOREIGN KEY(tenant_id,application_id,agent_version_id) REFERENCES hr_agent_version(tenant_id,application_id,id),
 FOREIGN KEY(tenant_id,application_id,model_id) REFERENCES hr_llm_model(tenant_id,application_id,id)
);
