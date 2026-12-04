-- Recoverable deletion of company versions and job categories; preserve all existing rows and constraints.
ALTER TABLE hr_company_profile ADD COLUMN IF NOT EXISTS archived boolean NOT NULL DEFAULT false;
ALTER TABLE hr_job_category ADD COLUMN IF NOT EXISTS archived boolean NOT NULL DEFAULT false;
