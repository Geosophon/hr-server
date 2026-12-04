-- Retain current HR-issued code for the scoped application list; old hashes are not reversible.
ALTER TABLE hr_offline_resume ADD COLUMN IF NOT EXISTS claim_code varchar(16);
