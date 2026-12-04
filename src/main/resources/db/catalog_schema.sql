CREATE TABLE IF NOT EXISTS hr_job_category (
 id bigint PRIMARY KEY, tenant_id varchar(64) NOT NULL, application_id varchar(64) NOT NULL,
 parent_id bigint, code varchar(64) NOT NULL, name varchar(100) NOT NULL,
 status varchar(20) NOT NULL DEFAULT 'enabled' CHECK(status IN ('enabled','disabled')),
 archived boolean NOT NULL DEFAULT false,
 sort_order int NOT NULL DEFAULT 0 CHECK(sort_order>=0), revision int NOT NULL DEFAULT 1,
 founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
 updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
 actor_type varchar(20) NOT NULL CHECK(actor_type IN ('employee','system')),
 UNIQUE(tenant_id,application_id,code), UNIQUE(tenant_id,application_id,id),
 FOREIGN KEY(tenant_id,application_id,parent_id) REFERENCES hr_job_category(tenant_id,application_id,id),
 CHECK(parent_id IS NULL OR parent_id<>id)
);
CREATE INDEX IF NOT EXISTS hr_category_parent_idx ON hr_job_category(tenant_id,application_id,parent_id,status);
ALTER TABLE hr_job ADD COLUMN IF NOT EXISTS category_id bigint;
ALTER TABLE hr_job ADD COLUMN IF NOT EXISTS category_name varchar(240) NOT NULL DEFAULT '待分类';
ALTER TABLE hr_job ADD COLUMN IF NOT EXISTS interview_duration_minutes int NOT NULL DEFAULT 30 CHECK(interview_duration_minutes BETWEEN 15 AND 180 AND interview_duration_minutes%15=0);
ALTER TABLE hr_job ADD COLUMN IF NOT EXISTS first_interview_mode varchar(20) NOT NULL DEFAULT 'digital' CHECK(first_interview_mode IN ('digital','human'));
DO $$ BEGIN
 IF NOT EXISTS(SELECT 1 FROM pg_constraint WHERE conname='hr_job_category_scope_fk' AND conrelid='hr_job'::regclass) THEN
  ALTER TABLE hr_job ADD CONSTRAINT hr_job_category_scope_fk FOREIGN KEY(tenant_id,application_id,category_id) REFERENCES hr_job_category(tenant_id,application_id,id);
 END IF;
END $$;
