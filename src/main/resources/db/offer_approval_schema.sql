CREATE TABLE IF NOT EXISTS hr_offer_approval_round (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 offer_id bigint NOT NULL REFERENCES hr_offer(id), round_no int NOT NULL CHECK(round_no>0),
 initiator_id bigint NOT NULL, initiator_name varchar(200) NOT NULL, source_revision int NOT NULL,
 role_chain jsonb NOT NULL CHECK(jsonb_typeof(role_chain)='array' AND jsonb_array_length(role_chain) BETWEEN 1 AND 3),
 current_node int NOT NULL CHECK(current_node>=0 AND current_node<jsonb_array_length(role_chain)),
 status varchar(20) NOT NULL CHECK(status IN ('pending','returned','rejected','approved','invalidated','cancelled')),
 content_snapshot jsonb NOT NULL, content_hash varchar(64) NOT NULL, submitted_at timestamp NOT NULL, completed_at timestamp,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,offer_id,round_no)
);
CREATE UNIQUE INDEX IF NOT EXISTS hr_offer_approval_active ON hr_offer_approval_round(tenant_id,application_id,offer_id) WHERE status='pending';
ALTER TABLE hr_offer ADD COLUMN IF NOT EXISTS approval_round_id bigint REFERENCES hr_offer_approval_round(id);
CREATE INDEX IF NOT EXISTS hr_offer_approval_events ON hr_audit(tenant_id,application_id,entity_id,found_time,id) WHERE entity_type='offer_approval';

-- Expand the existing allowlist without rewriting employee grants. Idempotent on re-run.
DO $$
BEGIN
 IF EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid='hr_employee_scope'::regclass AND conname='hr_employee_scope_role_id_check' AND pg_get_constraintdef(oid) NOT LIKE '%hr_general_manager%') THEN
  ALTER TABLE hr_employee_scope DROP CONSTRAINT hr_employee_scope_role_id_check;
  ALTER TABLE hr_employee_scope ADD CONSTRAINT hr_employee_scope_role_id_check CHECK(role_id IN ('hr_recruiter','hr_approver','hr_settings','hr_operator','hr_manager','hr_general_manager'));
 END IF;
END $$;
