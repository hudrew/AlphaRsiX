-- Tighten the private BLIND claim without widening access to registry tables.
-- A mismatch raises; the enclosing transaction cannot consume the wrong interval.
CREATE FUNCTION ah.claim_bound_blind(fingerprint_in text, workspace_in uuid, task_in uuid,
                                    family_in uuid, start_in bigint, end_in bigint,
                                    plan_in text, input_in text)
RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,ah AS $$
DECLARE claimed jsonb;
BEGIN
 IF workspace_in IS NULL OR task_in IS NULL OR family_in IS NULL OR start_in IS NULL OR end_in IS NULL
     OR start_in<=0 OR start_in>=end_in OR plan_in IS NULL OR input_in IS NULL
     OR plan_in !~ '^[0-9a-f]{64}$' OR input_in !~ '^[0-9a-f]{64}$' THEN
    RAISE EXCEPTION 'invalid private blind scope' USING ERRCODE='P0400';
 END IF;
 claimed := ah.request(fingerprint_in,'claim','{"queue":"BLIND"}'::jsonb);
 IF claimed->>'workspace' IS DISTINCT FROM workspace_in::text OR claimed->>'id' IS DISTINCT FROM task_in::text
    OR claimed->>'classification' IS DISTINCT FROM 'HOLDOUT' OR claimed->>'queue' IS DISTINCT FROM 'BLIND'
    OR claimed->>'epoch' IS DISTINCT FROM '1' OR claimed->>'plan' IS DISTINCT FROM plan_in
    OR claimed->>'input' IS DISTINCT FROM input_in
    OR claimed->'symbols' IS DISTINCT FROM '["XAUUSD"]'::jsonb THEN
    RAISE EXCEPTION 'private blind task did not match' USING ERRCODE='P0409';
 END IF;
 PERFORM 1 FROM ah.task t
   JOIN ah.experiment e ON e.workspace_id=t.workspace_id AND e.id=t.experiment_id
   JOIN ah.dataset_version d ON d.workspace_id=e.workspace_id AND d.id=e.version_id
   JOIN ah.holdout_use h ON h.workspace_id=t.workspace_id AND h.task_id=t.id
     AND h.experiment_id=e.id AND h.family_id=d.family_id AND h.start_ms=d.start_ms AND h.end_ms=d.end_ms
 WHERE t.workspace_id=workspace_in AND t.id=task_in AND t.state='RUNNING' AND t.lease_epoch=1
   AND e.approved AND e.plan_sha=plan_in AND d.classification='HOLDOUT' AND d.manifest_sha=input_in
   AND d.family_id=family_in AND d.start_ms=start_in AND d.end_ms=end_in
 FOR SHARE OF t,e,d;
 IF NOT FOUND THEN
    RAISE EXCEPTION 'private blind interval did not match custody scope' USING ERRCODE='P0409';
 END IF;
 RETURN claimed || jsonb_build_object('family_id',family_in,'start_ms',start_in,'end_ms',end_in);
END $$;
REVOKE ALL ON FUNCTION ah.claim_bound_blind(text,uuid,uuid,uuid,bigint,bigint,text,text) FROM PUBLIC;
