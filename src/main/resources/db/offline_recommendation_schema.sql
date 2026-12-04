-- A resume can be collected before HR knows its target job. Preserve the existing FK.
ALTER TABLE hr_offline_resume ALTER COLUMN job_id DROP NOT NULL;
ALTER TABLE hr_offline_resume ADD COLUMN IF NOT EXISTS recommend_jobs boolean NOT NULL DEFAULT false;
