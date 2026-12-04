-- Additive only: legacy tasks retain the Tencent provider and no new sending authority.
ALTER TABLE hr_appointment ADD COLUMN IF NOT EXISTS meeting_provider varchar(20);
ALTER TABLE hr_meeting_task ADD COLUMN IF NOT EXISTS provider varchar(20) NOT NULL DEFAULT 'tencent';
ALTER TABLE hr_meeting_task ADD COLUMN IF NOT EXISTS provider_context jsonb NOT NULL DEFAULT '{}'::jsonb;
ALTER TABLE hr_meeting_task ADD COLUMN IF NOT EXISTS preview_payload jsonb NOT NULL DEFAULT '{}'::jsonb;
ALTER TABLE hr_meeting_task ADD COLUMN IF NOT EXISTS send_state varchar(24);
ALTER TABLE hr_meeting_task ADD COLUMN IF NOT EXISTS send_confirmed_by bigint;
ALTER TABLE hr_meeting_task ADD COLUMN IF NOT EXISTS send_confirmed_at timestamp;
ALTER TABLE hr_calendar_sync ADD COLUMN IF NOT EXISTS desired_dispatch_id bigint;
ALTER TABLE hr_calendar_sync ADD COLUMN IF NOT EXISTS synced_dispatch_id bigint;
CREATE INDEX IF NOT EXISTS hr_notification_meeting_dispatch_idx ON hr_notification_task(tenant_id,application_id,(payload->>'meetingTaskId')) WHERE payload->>'meetingTaskId' IS NOT NULL;
