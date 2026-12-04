CREATE UNIQUE INDEX IF NOT EXISTS hr_appointment_scope_id ON hr_appointment(tenant_id,application_id,id);
CREATE TABLE IF NOT EXISTS hr_calendar_sync (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 appointment_id bigint NOT NULL, desired_revision integer NOT NULL, synced_revision integer,
 action varchar(12) NOT NULL CHECK(action IN ('upsert','cancel')),
 state varchar(24) NOT NULL CHECK(state IN ('pending','running','blocked','failed','unknown','synced','cancelled')),
 external_id varchar(200), attempts integer NOT NULL DEFAULT 0, lease_until timestamp,
 error_code varchar(80), error_message varchar(300),
 founder bigint NOT NULL, founder_name varchar(100) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(100) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(30) NOT NULL,
 UNIQUE(tenant_id,application_id,appointment_id),
 FOREIGN KEY(tenant_id,application_id,appointment_id) REFERENCES hr_appointment(tenant_id,application_id,id)
);
CREATE INDEX IF NOT EXISTS hr_calendar_sync_pending ON hr_calendar_sync(tenant_id,application_id,state,update_time);
