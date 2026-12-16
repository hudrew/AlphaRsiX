-- Only new publications need a matching independently verified attempt.
CREATE FUNCTION ah.require_sealed_publication() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,ah AS $$
BEGIN
 IF EXISTS (SELECT 1 FROM publication WHERE workspace_id=NEW.workspace_id AND task_id=NEW.task_id)
 THEN RETURN NEW; END IF;

 PERFORM 1 FROM task t
 JOIN experiment e ON e.workspace_id=t.workspace_id AND e.id=t.experiment_id
 JOIN dataset_version d ON d.workspace_id=e.workspace_id AND d.id=e.version_id
 JOIN artifact a ON a.workspace_id=t.workspace_id AND a.task_id=t.id AND a.lease_epoch=t.lease_epoch
 WHERE t.workspace_id=NEW.workspace_id AND t.id=NEW.task_id AND t.state='SUCCEEDED'
   AND e.approved AND a.bundle_sha256 IS NOT NULL
   AND (NOT e.independent_receipt OR EXISTS (
       SELECT 1 FROM sealed_receipt_ticket r WHERE r.workspace_id=t.workspace_id
         AND r.task_id=t.id AND r.lease_epoch=a.lease_epoch AND r.completed_at IS NOT NULL
         AND (r.experiment_id,r.version_id,r.plan_sha,r.manifest_sha,r.symbols,r.classification)
             = (e.id,d.id,e.plan_sha,d.manifest_sha,ah.sorted_symbols(e.symbols),d.classification)
       FOR SHARE OF r))
 FOR SHARE OF t,e,d,a;
 IF NOT FOUND THEN
   RAISE EXCEPTION 'approved independent research receipt required for publication' USING ERRCODE='P0409';
 END IF;
 RETURN NEW;
END $$;

CREATE TRIGGER require_sealed_publication BEFORE INSERT ON ah.publication
 FOR EACH ROW EXECUTE FUNCTION ah.require_sealed_publication();
