-- Additive migration; retain all receipts and history on rollback.
CREATE TABLE IF NOT EXISTS hr_meeting_arrangement_send (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 appointment_id bigint NOT NULL, appointment_revision integer NOT NULL, participant_revision integer NOT NULL,
 request_id varchar(100) NOT NULL, send_kind varchar(20) NOT NULL, snapshot jsonb NOT NULL, confirmed_at timestamp NOT NULL,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(30) NOT NULL,
 UNIQUE(tenant_id,application_id,id), UNIQUE(tenant_id,application_id,appointment_id,request_id),
 FOREIGN KEY(tenant_id,application_id,appointment_id) REFERENCES hr_appointment(tenant_id,application_id,id)
);
CREATE INDEX IF NOT EXISTS hr_arrangement_send_history ON hr_meeting_arrangement_send(tenant_id,application_id,appointment_id,id DESC);
CREATE TABLE IF NOT EXISTS hr_meeting_arrangement_delivery (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 send_id bigint NOT NULL, recipient_kind varchar(20) NOT NULL, recipient_id bigint NOT NULL, recipient_name varchar(200) NOT NULL,
 recipient_role varchar(20) NOT NULL, channel varchar(20) NOT NULL, notification_task_id bigint,
 calendar_sync_id bigint, state varchar(30) NOT NULL, attempts integer NOT NULL DEFAULT 0,
 error_code varchar(80), error_message varchar(300), external_id varchar(200), accepted_at timestamp, finished_at timestamp,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(30) NOT NULL,
 UNIQUE(send_id,recipient_kind,recipient_id,channel),
 FOREIGN KEY(tenant_id,application_id,send_id) REFERENCES hr_meeting_arrangement_send(tenant_id,application_id,id)
);
CREATE INDEX IF NOT EXISTS hr_arrangement_delivery_notice ON hr_meeting_arrangement_delivery(notification_task_id);
CREATE TABLE IF NOT EXISTS hr_meeting_copy_calendar (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 appointment_id bigint NOT NULL, recipient_id bigint NOT NULL, connection_id bigint, app_id bigint, member varchar(64), desired_send_id bigint NOT NULL, synced_send_id bigint,
 desired_revision integer NOT NULL, action varchar(12) NOT NULL, state varchar(24) NOT NULL, external_id varchar(200),
 attempts integer NOT NULL DEFAULT 0, lease_until timestamp, error_code varchar(80), error_message varchar(300),
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(30) NOT NULL,
 UNIQUE(tenant_id,application_id,appointment_id,recipient_id),
 FOREIGN KEY(tenant_id,application_id,appointment_id) REFERENCES hr_appointment(tenant_id,application_id,id),
 FOREIGN KEY(tenant_id,application_id,desired_send_id) REFERENCES hr_meeting_arrangement_send(tenant_id,application_id,id)
);
CREATE INDEX IF NOT EXISTS hr_copy_calendar_due ON hr_meeting_copy_calendar(tenant_id,application_id,state,update_time);
ALTER TABLE hr_calendar_sync ADD COLUMN IF NOT EXISTS desired_send_id bigint;
ALTER TABLE hr_calendar_sync ADD COLUMN IF NOT EXISTS synced_send_id bigint;
