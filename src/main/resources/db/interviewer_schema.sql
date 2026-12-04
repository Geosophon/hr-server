CREATE TABLE IF NOT EXISTS hr_interviewer (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 employee_id bigint NOT NULL, employee_name varchar(200) NOT NULL,
 enabled boolean NOT NULL DEFAULT true, weekly_limit int NOT NULL DEFAULT 3 CHECK(weekly_limit BETWEEN 1 AND 30),
 timezone varchar(64) NOT NULL DEFAULT 'Asia/Shanghai' CHECK(timezone='Asia/Shanghai'), revision int NOT NULL DEFAULT 1,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,employee_id), UNIQUE(tenant_id,application_id,id)
);
CREATE TABLE IF NOT EXISTS hr_interviewer_category (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 interviewer_id bigint NOT NULL, category_id bigint NOT NULL, enabled boolean NOT NULL DEFAULT true,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,interviewer_id,category_id),
 FOREIGN KEY(tenant_id,application_id,interviewer_id) REFERENCES hr_interviewer(tenant_id,application_id,id),
 FOREIGN KEY(tenant_id,application_id,category_id) REFERENCES hr_job_category(tenant_id,application_id,id)
);
CREATE TABLE IF NOT EXISTS hr_interviewer_availability (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 interviewer_id bigint NOT NULL, weekday int NOT NULL CHECK(weekday BETWEEN 1 AND 7),
 start_minute int NOT NULL CHECK(start_minute BETWEEN 0 AND 1425), end_minute int NOT NULL CHECK(end_minute BETWEEN 15 AND 1440),
 enabled boolean NOT NULL DEFAULT true, CHECK(start_minute<end_minute),
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 FOREIGN KEY(tenant_id,application_id,interviewer_id) REFERENCES hr_interviewer(tenant_id,application_id,id)
);
CREATE TABLE IF NOT EXISTS hr_interviewer_exception (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 interviewer_id bigint NOT NULL, date_local date NOT NULL, start_minute int NOT NULL, end_minute int NOT NULL,
 available boolean NOT NULL, reason varchar(200) NOT NULL DEFAULT '', enabled boolean NOT NULL DEFAULT true,
 CHECK(start_minute BETWEEN 0 AND 1425 AND end_minute BETWEEN 15 AND 1440 AND start_minute<end_minute),
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 FOREIGN KEY(tenant_id,application_id,interviewer_id) REFERENCES hr_interviewer(tenant_id,application_id,id)
);
CREATE INDEX IF NOT EXISTS hr_interviewer_exception_day_idx ON hr_interviewer_exception(tenant_id,application_id,interviewer_id,date_local) WHERE enabled;

-- Empty lists preserve unrestricted rounds for existing and newly synchronized interviewers.
ALTER TABLE hr_interviewer ADD COLUMN IF NOT EXISTS included_rounds jsonb NOT NULL DEFAULT '[]'::jsonb CHECK(jsonb_typeof(included_rounds)='array');
ALTER TABLE hr_interviewer ADD COLUMN IF NOT EXISTS excluded_rounds jsonb NOT NULL DEFAULT '[]'::jsonb CHECK(jsonb_typeof(excluded_rounds)='array');

-- Job scopes belong to the stable job, never its publication version or status.
ALTER TABLE hr_job ADD COLUMN IF NOT EXISTS interviewer_revision int NOT NULL DEFAULT 1 CHECK(interviewer_revision>0);
CREATE UNIQUE INDEX IF NOT EXISTS hr_job_scope_id ON hr_job(tenant_id,application_id,id);
CREATE TABLE IF NOT EXISTS hr_interviewer_job (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 interviewer_id bigint NOT NULL, job_id bigint NOT NULL, enabled boolean NOT NULL DEFAULT true,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id,interviewer_id,job_id),
 FOREIGN KEY(tenant_id,application_id,interviewer_id) REFERENCES hr_interviewer(tenant_id,application_id,id),
 FOREIGN KEY(tenant_id,application_id,job_id) REFERENCES hr_job(tenant_id,application_id,id)
);
CREATE INDEX IF NOT EXISTS hr_interviewer_job_lookup ON hr_interviewer_job(tenant_id,application_id,job_id,interviewer_id) WHERE enabled;
-- A durable one-time boundary: re-running migration must never restore a manually removed scope.
CREATE TABLE IF NOT EXISTS hr_interviewer_job_migration (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 manifest jsonb NOT NULL DEFAULT '[]'::jsonb,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL, actor_type varchar(20) NOT NULL,
 UNIQUE(tenant_id,application_id)
);
