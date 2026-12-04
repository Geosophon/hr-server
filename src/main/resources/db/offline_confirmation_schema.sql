-- Additive current confirmation facts; historical changes remain in hr_audit.
ALTER TABLE hr_schedule_proposal ADD COLUMN IF NOT EXISTS confirmation_details jsonb NOT NULL DEFAULT '{}'::jsonb;
