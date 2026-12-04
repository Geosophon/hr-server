ALTER TABLE hr_company_profile ADD COLUMN IF NOT EXISTS addresses jsonb NOT NULL DEFAULT '[]'::jsonb;
ALTER TABLE hr_appointment ADD COLUMN IF NOT EXISTS meeting_address varchar(1000);
