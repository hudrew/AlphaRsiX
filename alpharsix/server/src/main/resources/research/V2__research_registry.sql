CREATE SCHEMA ah;
REVOKE ALL ON SCHEMA ah FROM PUBLIC;
CREATE TABLE ah.workspace(id uuid PRIMARY KEY DEFAULT gen_random_uuid(), code text UNIQUE NOT NULL);
CREATE TABLE ah.principal(id uuid PRIMARY KEY DEFAULT gen_random_uuid(), enabled boolean NOT NULL DEFAULT true);
CREATE TABLE ah.membership(
 workspace_id uuid REFERENCES ah.workspace, principal_id uuid REFERENCES ah.principal,
 capability text NOT NULL CHECK (capability IN ('READ','MANAGE','WORKER','VALIDATOR')),
 PRIMARY KEY(workspace_id,principal_id));
CREATE TABLE ah.credential(
 fingerprint text PRIMARY KEY CHECK(fingerprint ~ '^[0-9a-f]{64}$'),
 workspace_id uuid NOT NULL, principal_id uuid NOT NULL, expires_at timestamptz NOT NULL,
 revoked boolean NOT NULL DEFAULT false,
 FOREIGN KEY(workspace_id,principal_id) REFERENCES ah.membership);
CREATE TABLE ah.audit_event(
 id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, workspace_id uuid NOT NULL,
 actor uuid NOT NULL, action text NOT NULL, resource_id uuid, created_at timestamptz NOT NULL DEFAULT clock_timestamp());
CREATE TABLE ah.dataset_version(
 workspace_id uuid REFERENCES ah.workspace, id uuid DEFAULT gen_random_uuid(),
 manifest_sha text NOT NULL CHECK(manifest_sha ~ '^[0-9a-f]{64}$'),
 classification text NOT NULL CHECK(classification IN ('SYNTHETIC','TRAIN','HOLDOUT')),
 family_id uuid NOT NULL, start_ms bigint NOT NULL, end_ms bigint NOT NULL CHECK(end_ms>start_ms),
 PRIMARY KEY(workspace_id,id), UNIQUE(workspace_id,manifest_sha));
CREATE TABLE ah.experiment(
 workspace_id uuid NOT NULL, id uuid DEFAULT gen_random_uuid(), version_id uuid NOT NULL,
 plan_sha text NOT NULL CHECK(plan_sha ~ '^[0-9a-f]{64}$'),
 approved boolean NOT NULL DEFAULT false,
 FOREIGN KEY(workspace_id,version_id) REFERENCES ah.dataset_version,
 PRIMARY KEY(workspace_id,id), UNIQUE(workspace_id,version_id,plan_sha));
-- The global family comes from privileged registration, never from worker input.
CREATE TABLE ah.holdout_use(
 family_id uuid NOT NULL, start_ms bigint NOT NULL, end_ms bigint NOT NULL,
 workspace_id uuid NOT NULL, experiment_id uuid NOT NULL, task_id uuid NOT NULL,
 consumed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY(family_id,start_ms,end_ms),
 FOREIGN KEY(workspace_id,experiment_id) REFERENCES ah.experiment);
CREATE FUNCTION ah.guard_holdout() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_OP <> 'INSERT' THEN RAISE EXCEPTION 'append only'; END IF;
 PERFORM pg_advisory_xact_lock(hashtextextended(NEW.family_id::text,0));
 IF EXISTS(SELECT 1 FROM ah.holdout_use WHERE family_id=NEW.family_id
            AND start_ms<NEW.end_ms AND end_ms>NEW.start_ms) THEN
    RAISE EXCEPTION 'holdout consumed' USING ERRCODE='23505';
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER protect_holdout BEFORE INSERT OR UPDATE OR DELETE ON ah.holdout_use
 FOR EACH ROW EXECUTE FUNCTION ah.guard_holdout();
