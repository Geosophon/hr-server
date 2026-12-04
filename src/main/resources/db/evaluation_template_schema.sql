ALTER TABLE hr_evaluation ADD COLUMN IF NOT EXISTS evaluation_details jsonb;
ALTER TABLE hr_interview_result ALTER COLUMN score DROP NOT NULL;
ALTER TABLE hr_interview_result DROP CONSTRAINT IF EXISTS hr_interview_result_conclusion_check;
ALTER TABLE hr_interview_result ADD CONSTRAINT hr_interview_result_conclusion_check CHECK(conclusion IN ('pass','reject','next_round','reserve'));
