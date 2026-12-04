-- HR business schema; operator runs as the hr account with search_path=hr.
CREATE TABLE IF NOT EXISTS hr_job (
    id bigint PRIMARY KEY,
    tenant_id varchar(64) NOT NULL,
    application_id varchar(64) NOT NULL,
    job_code varchar(64) NOT NULL,
    title varchar(120) NOT NULL,
    department_id bigint NOT NULL,
    department_name varchar(200) NOT NULL,
    location varchar(1000) NOT NULL,
    location_regions text NOT NULL DEFAULT '[]',
    headcount integer CHECK (headcount BETWEEN 1 AND 9999),
    target_type varchar(20) NOT NULL CHECK (target_type IN ('campus','social','any')),
    education varchar(20) NOT NULL CHECK (education IN ('any','secondary','college','bachelor','master','doctor')),
    major varchar(1000) NOT NULL DEFAULT '',
    responsibilities text NOT NULL,
    requirements text NOT NULL,
    salary_text varchar(200) NOT NULL DEFAULT '',
    experience_text varchar(500) NOT NULL DEFAULT '',
    public_note varchar(2000) NOT NULL DEFAULT '',
    internal_note varchar(2000) NOT NULL DEFAULT '',
    sort_order integer NOT NULL DEFAULT 0 CHECK (sort_order BETWEEN 0 AND 999999),
    status varchar(20) NOT NULL DEFAULT 'draft' CHECK (status IN ('draft','published','closed')),
    archived boolean NOT NULL DEFAULT false,
    revision integer NOT NULL DEFAULT 1 CHECK (revision > 0),
    version_no integer NOT NULL DEFAULT 0 CHECK (version_no >= 0),
    published_version_id bigint,
    published_revision integer,
    published_at timestamp,
    closed_at timestamp,
    founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
    updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
    UNIQUE (tenant_id,application_id,job_code),
    UNIQUE (id,tenant_id,application_id),
    CHECK (status <> 'published' OR published_version_id IS NOT NULL)
);
CREATE TABLE IF NOT EXISTS hr_job_version (
    id bigint PRIMARY KEY,
    tenant_id varchar(64) NOT NULL,
    application_id varchar(64) NOT NULL,
    job_id bigint NOT NULL,
    version_no integer NOT NULL CHECK (version_no > 0),
    source_revision integer NOT NULL CHECK (source_revision > 0),
    sort_order integer NOT NULL,
    snapshot jsonb NOT NULL CHECK (jsonb_typeof(snapshot)='object'),
    published_at timestamp NOT NULL,
    founder bigint NOT NULL, founder_name varchar(200) NOT NULL, found_time timestamp NOT NULL,
    updater bigint NOT NULL, updater_name varchar(200) NOT NULL, update_time timestamp NOT NULL,
    UNIQUE (job_id,version_no),
    UNIQUE (id,job_id,tenant_id,application_id),
    FOREIGN KEY (job_id,tenant_id,application_id) REFERENCES hr_job(id,tenant_id,application_id)
);
-- Idempotent second half of the cyclic ownership constraint.
DO $$ BEGIN
 IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid='hr_job'::regclass AND conname='hr_job_published_version_fk') THEN
 ALTER TABLE hr_job ADD CONSTRAINT hr_job_published_version_fk
 FOREIGN KEY (published_version_id,id,tenant_id,application_id)
 REFERENCES hr_job_version(id,job_id,tenant_id,application_id);
 END IF;
END $$;
CREATE INDEX IF NOT EXISTS hr_job_scope_status_idx ON hr_job(tenant_id,application_id,status);
CREATE INDEX IF NOT EXISTS hr_job_version_history_idx ON hr_job_version(tenant_id,application_id,job_id,version_no DESC);

-- Unknown recruitment quotas remain NULL; archived jobs retain referenced history.
ALTER TABLE hr_job ALTER COLUMN headcount DROP NOT NULL;
ALTER TABLE hr_job ADD COLUMN IF NOT EXISTS archived boolean NOT NULL DEFAULT false;
ALTER TABLE hr_job ADD COLUMN IF NOT EXISTS location_regions text NOT NULL DEFAULT '[]';
ALTER TABLE hr_job ALTER COLUMN location TYPE varchar(1000);
