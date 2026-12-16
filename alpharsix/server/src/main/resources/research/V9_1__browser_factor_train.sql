-- Browser entry for registered TRAIN experiments only; does not alter existing queues/receipts.
CREATE FUNCTION ah.factor_train_request(fingerprint_in text, op text, body jsonb)
RETURNS jsonb LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,ah AS $$
DECLARE
    w uuid; eid uuid; factor text; answer jsonb;
BEGIN
    SELECT c.workspace_id INTO w
    FROM credential c JOIN membership m USING (workspace_id, principal_id)
    JOIN principal p ON p.id=c.principal_id
    WHERE c.fingerprint=fingerprint_in AND NOT c.revoked AND c.expires_at>clock_timestamp()
        AND p.enabled AND m.capability='MANAGE' FOR SHARE OF c,m,p;
    IF NOT FOUND THEN RETURN '{"error":403}'; END IF;
    IF op='list' THEN
        RETURN jsonb_build_object(
            'queueEnabled', EXISTS(SELECT 1 FROM queue WHERE workspace_id=w AND code='DEV' AND enabled),
            'registrations', COALESCE((SELECT jsonb_agg(to_jsonb(r)) FROM (
                SELECT e.id AS experiment,d.id AS dataset,d.start_ms AS "startMs",d.end_ms AS "endMs",e.symbols
                FROM experiment e JOIN dataset_version d ON (d.workspace_id,d.id)=(e.workspace_id,e.version_id)
                WHERE e.workspace_id=w AND e.approved AND d.classification='TRAIN'
                ORDER BY d.end_ms DESC,e.id LIMIT 100
            ) r),'[]'::jsonb),
            'tasks', COALESCE((SELECT jsonb_agg(to_jsonb(v)) FROM (
                SELECT t.id,t.state,t.created_at AS "createdAt",e.id AS experiment,d.id AS dataset,
                       ah.safe_summary(a.summary) AS summary
                FROM task t JOIN experiment e ON (e.workspace_id,e.id)=(t.workspace_id,t.experiment_id)
                JOIN dataset_version d ON (d.workspace_id,d.id)=(e.workspace_id,e.version_id)
                LEFT JOIN artifact a ON (a.workspace_id,a.task_id)=(t.workspace_id,t.id)
                WHERE t.workspace_id=w AND e.approved AND d.classification='TRAIN' AND t.queue_code='DEV'
                ORDER BY t.created_at DESC,t.id LIMIT 50
            ) v),'[]'::jsonb));
    ELSIF op='submit' THEN
        factor := body->>'factor';
        IF factor IS NULL OR factor NOT IN ('mtf_01','rev_01') OR body->>'experiment' IS NULL
        THEN RETURN '{"error":400}'; END IF;
        eid := (body->>'experiment')::uuid;
        PERFORM 1 FROM experiment e JOIN dataset_version d ON (d.workspace_id,d.id)=(e.workspace_id,e.version_id)
        WHERE e.workspace_id=w AND e.id=eid AND e.approved AND d.classification='TRAIN' FOR SHARE OF e,d;
        IF NOT FOUND THEN RETURN '{"error":403}'; END IF;
        -- ALPHA-001 calculates both metrics against the same frozen run. Both views reuse its task.
        answer := ah.request(fingerprint_in,'submit',
            jsonb_build_object('key','factor-train-'||eid::text,'experiment',eid));
        IF answer ? 'error' THEN RETURN answer; END IF;
        RETURN answer || jsonb_build_object('factor',factor);
    ELSE
        RETURN '{"error":400}';
    END IF;
EXCEPTION WHEN invalid_text_representation THEN RETURN '{"error":400}';
END
$$;
REVOKE ALL ON FUNCTION ah.factor_train_request(text,text,jsonb) FROM PUBLIC;
