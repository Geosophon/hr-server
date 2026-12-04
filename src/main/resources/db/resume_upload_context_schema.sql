ALTER TABLE hr_asset ADD COLUMN IF NOT EXISTS upload_context jsonb NOT NULL DEFAULT '{}'::jsonb;
CREATE INDEX IF NOT EXISTS hr_asset_candidate_resume_idx ON hr_asset(tenant_id,application_id,candidate_id,found_time DESC) WHERE kind='resume' AND status='validated';
