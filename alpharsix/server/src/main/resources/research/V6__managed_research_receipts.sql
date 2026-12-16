-- Approved experiment metadata binds the reported universe to a specific registered plan and dataset.
-- Historical registrations keep their original four-symbol behavior. Only trusted registration can set symbols.
CREATE FUNCTION ah.sorted_symbols(symbols text[]) RETURNS text[]
 LANGUAGE sql IMMUTABLE STRICT SET search_path=pg_catalog AS $$
 SELECT array_agg(symbol ORDER BY symbol COLLATE "C") FROM unnest(symbols) AS s(symbol)
$$;

CREATE FUNCTION ah.valid_universe(symbols text[]) RETURNS boolean
 LANGUAGE sql IMMUTABLE STRICT SET search_path=pg_catalog AS $$
 SELECT array_ndims(symbols)=1 AND array_lower(symbols, 1)=1
   AND count(*) BETWEEN 1 AND 128 AND count(DISTINCT symbol)=count(*)
   AND bool_and(symbol COLLATE "C" ~ '^[A-Z0-9._-]{2,24}$')
 FROM unnest(symbols) AS s(symbol)
$$;

ALTER TABLE ah.experiment ADD COLUMN symbols text[] NOT NULL
 DEFAULT ARRAY['EURUSD','GBPJPY','USDJPY','XAUUSD']
 CHECK (ah.valid_universe(symbols) IS TRUE);

-- Canonical JSONB summary digest, computed by PostgreSQL rather than accepted from the worker.
ALTER TABLE ah.artifact ADD CONSTRAINT artifact_summary_digest
 CHECK (sha256 = encode(pg_catalog.sha256(convert_to(summary::text,'UTF8')),'hex'));

-- Validate projected values before storing a receipt. Missing/null optional metrics remain valid
-- (for example, no estimable rank IC with insufficient samples).
CREATE FUNCTION ah.valid_receipt_metrics(doc jsonb) RETURNS boolean
 LANGUAGE plpgsql IMMUTABLE STRICT SET search_path=pg_catalog,ah AS $$
DECLARE
 entry jsonb; count_a int; count_b int; count_c int; count_d int; count_total bigint := 0;
 field jsonb;
BEGIN
 IF (doc->>'samples')::int < 0 THEN RETURN false; END IF;
 FOR entry IN SELECT value FROM jsonb_each(doc->'results') LOOP
   IF jsonb_typeof(entry#>'{counts,A}') IS DISTINCT FROM 'number'
      OR jsonb_typeof(entry#>'{counts,B}') IS DISTINCT FROM 'number'
      OR jsonb_typeof(entry#>'{counts,C}') IS DISTINCT FROM 'number'
      OR jsonb_typeof(entry#>'{counts,D}') IS DISTINCT FROM 'number'
      THEN RETURN false; END IF;
   count_a := (entry#>>'{counts,A}')::int;
   count_b := (entry#>>'{counts,B}')::int;
   count_c := (entry#>>'{counts,C}')::int;
   count_d := (entry#>>'{counts,D}')::int;
   IF least(count_b,count_c,count_d)<0 OR count_a<>count_b::bigint+count_c+count_d THEN RETURN false; END IF;
   count_total := count_total + count_a;
   FOREACH field IN ARRAY ARRAY[entry->'coverage',entry->'delta_bc',entry#>'{rev,rank_ic}',entry->'holm'] LOOP
     IF field IS NOT NULL AND jsonb_typeof(field) NOT IN ('number','null') THEN RETURN false; END IF;
   END LOOP;
 END LOOP;
 RETURN count_total <= (doc->>'samples')::int;
EXCEPTION WHEN invalid_text_representation OR numeric_value_out_of_range THEN
 RETURN false;
END $$;

-- Each call is one short transaction. The server verifies files between the prepare and state-change calls.
CREATE OR REPLACE FUNCTION ah.request(fingerprint_in text, op text, body jsonb)
 RETURNS jsonb LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,ah AS $$
DECLARE
 w uuid; actor_id uuid; cap text; q text; eid uuid; tid uuid; key_in text;
 item ah.task; dataset ah.dataset_version; prior ah.idempotency_record;
 result jsonb; report jsonb; proof jsonb; context jsonb; digest text; plan text; rec record;
 sealed_bundle text; completed_retry boolean; credential_until timestamptz; expected_symbols text[];
BEGIN
 SELECT c.workspace_id,c.principal_id,m.capability,c.expires_at INTO w,actor_id,cap,credential_until
 FROM credential c JOIN membership m USING(workspace_id,principal_id)
 JOIN principal p ON p.id=c.principal_id
 WHERE c.fingerprint=fingerprint_in AND NOT c.revoked AND c.expires_at>clock_timestamp() AND p.enabled
 FOR SHARE OF c,m,p;
 IF NOT FOUND THEN RETURN '{"error":403}'; END IF;
 IF op='list' AND cap IN ('READ','MANAGE') THEN
   SELECT jsonb_agg(to_jsonb(v)) INTO result FROM (
    SELECT t.id,t.state,t.lease_epoch,t.created_at,t.lease_until,t.queue_code,
      (pub.task_id IS NOT NULL) published,
      CASE WHEN pub.task_id IS NOT NULL OR cap='MANAGE' THEN ah.safe_summary(a.summary) END summary
    FROM task t LEFT JOIN publication pub ON pub.workspace_id=w AND pub.task_id=t.id
    LEFT JOIN artifact a ON a.workspace_id=w AND a.task_id=t.id
    WHERE t.workspace_id=w AND (cap='MANAGE' OR pub.task_id IS NOT NULL)
    ORDER BY t.created_at DESC,t.id LIMIT 50) v;
   RETURN jsonb_build_object('tasks',coalesce(result,'[]'),'manage',cap='MANAGE',
    'experiments',CASE WHEN cap='MANAGE' THEN
     (SELECT jsonb_agg(e.id) FROM experiment e WHERE e.workspace_id=w AND e.approved) END,
    'pending',CASE WHEN cap='MANAGE' THEN (SELECT count(*) FROM outbox WHERE workspace_id=w AND delivered_at IS NULL) END);
 ELSIF op='submit' AND cap='MANAGE' THEN
   key_in:=body->>'key'; eid:=(body->>'experiment')::uuid;
   IF key_in IS NULL OR key_in !~ '^[a-zA-Z0-9_-]{8,100}$' THEN RETURN '{"error":400}'; END IF;
   PERFORM pg_advisory_xact_lock(hashtextextended(w::text||actor_id::text||key_in,1));
   SELECT * INTO prior FROM idempotency_record WHERE workspace_id=w AND actor=actor_id AND request_key=key_in;
   IF FOUND THEN
     IF prior.experiment_id IS DISTINCT FROM eid THEN RETURN '{"error":409}'; END IF;
     RETURN jsonb_build_object('id',prior.task_id);
   END IF;
   SELECT d.* INTO dataset FROM experiment e JOIN dataset_version d ON d.workspace_id=w AND d.id=e.version_id
    WHERE e.workspace_id=w AND e.id=eid AND e.approved FOR SHARE OF e;
   IF NOT FOUND THEN RETURN '{"error":403}'; END IF;
   q:=CASE WHEN dataset.classification='HOLDOUT' THEN 'BLIND' ELSE 'DEV' END;
   PERFORM 1 FROM queue WHERE workspace_id=w AND code=q AND enabled FOR UPDATE;
   IF NOT FOUND THEN RETURN '{"error":409}'; END IF;
   INSERT INTO task(workspace_id,experiment_id,queue_code) VALUES(w,eid,q)
    ON CONFLICT DO NOTHING RETURNING id INTO tid;
   IF NOT FOUND THEN
     SELECT id INTO tid FROM task WHERE workspace_id=w AND experiment_id=eid;
     INSERT INTO idempotency_record VALUES(w,actor_id,key_in,eid,tid);
     RETURN jsonb_build_object('id',tid);
   END IF;
   INSERT INTO idempotency_record VALUES(w,actor_id,key_in,eid,tid);
 ELSIF op='claim' AND cap IN ('WORKER','VALIDATOR') THEN
   q:=CASE WHEN cap='VALIDATOR' THEN 'BLIND' ELSE 'DEV' END;
   IF body ? 'queue' AND (body->>'queue') IS DISTINCT FROM q THEN RETURN '{"error":403}'; END IF;
   PERFORM 1 FROM queue WHERE workspace_id=w AND code=q AND enabled FOR UPDATE;
   IF NOT FOUND THEN RETURN '{"error":403}'; END IF;
   FOR rec IN SELECT * FROM task WHERE workspace_id=w AND queue_code=q
     AND state IN ('RUNNING','CANCELLING') AND lease_until<=clock_timestamp() FOR UPDATE LOOP
     UPDATE task_attempt SET ended_at=clock_timestamp(),outcome='EXPIRED'
       WHERE workspace_id=w AND task_id=rec.id AND lease_epoch=rec.lease_epoch;
     UPDATE task SET state=CASE WHEN rec.state='CANCELLING' THEN 'CANCELLED'
       WHEN rec.lease_epoch>=3 OR q='BLIND' THEN 'FAILED' ELSE 'QUEUED' END,
       available_at=clock_timestamp()+make_interval(secs=>power(2,rec.lease_epoch)+random()),
       worker_id=null,lease_until=null WHERE workspace_id=w AND id=rec.id;
     INSERT INTO audit_event(workspace_id,actor,action,resource_id) VALUES(w,actor_id,'expired',rec.id);
   END LOOP;
   IF EXISTS(SELECT 1 FROM task WHERE workspace_id=w AND queue_code=q AND state IN ('RUNNING','CANCELLING'))
     THEN RETURN '{}'; END IF;
   SELECT t.* INTO item FROM task t JOIN experiment e ON e.workspace_id=w AND e.id=t.experiment_id
    WHERE t.workspace_id=w AND t.queue_code=q AND t.state='QUEUED' AND e.approved AND t.available_at<=clock_timestamp()
    ORDER BY t.available_at,t.id LIMIT 1 FOR UPDATE OF t SKIP LOCKED;
   IF NOT FOUND THEN RETURN '{}'; END IF;
   tid:=item.id;
   SELECT plan_sha, ah.sorted_symbols(symbols) INTO plan, expected_symbols FROM experiment
     WHERE workspace_id=w AND id=item.experiment_id AND approved FOR SHARE;
   IF NOT FOUND THEN RETURN '{"error":403}'; END IF;
   SELECT d.* INTO dataset FROM dataset_version d JOIN experiment e ON e.workspace_id=w AND e.version_id=d.id
     WHERE d.workspace_id=w AND e.id=item.experiment_id;
   IF q='BLIND' THEN
     BEGIN
       INSERT INTO holdout_use VALUES(dataset.family_id,dataset.start_ms,dataset.end_ms,w,item.experiment_id,tid);
     EXCEPTION WHEN unique_violation THEN
       UPDATE task SET state='FAILED' WHERE workspace_id=w AND id=tid;
       INSERT INTO audit_event(workspace_id,actor,action,resource_id) VALUES(w,actor_id,'blind-denied',tid);
       RETURN '{"error":409}';
     END;
   END IF;
   UPDATE task SET state='RUNNING',worker_id=actor_id,lease_epoch=lease_epoch+1,
     lease_until=clock_timestamp()+interval '60 seconds' WHERE workspace_id=w AND id=tid RETURNING * INTO item;
   INSERT INTO task_attempt(workspace_id,task_id,lease_epoch,worker_id) VALUES(w,tid,item.lease_epoch,actor_id);
   result:=jsonb_build_object('id',tid,'epoch',item.lease_epoch,'input',dataset.manifest_sha,'plan',plan,
     'workspace',w,'queue',q,'classification',dataset.classification,'symbols',expected_symbols);
 ELSE
   tid:=(body->>'id')::uuid;
   SELECT * INTO item FROM task WHERE workspace_id=w AND id=tid FOR UPDATE;
   IF NOT FOUND THEN RETURN '{"error":403}'; END IF;
   IF op='cancel' AND cap='MANAGE' THEN
     IF item.state NOT IN ('QUEUED','RUNNING') THEN RETURN '{"error":409}'; END IF;
     UPDATE task SET state=CASE WHEN state='QUEUED' THEN 'CANCELLED' ELSE 'CANCELLING' END
       WHERE workspace_id=w AND id=tid;
   ELSIF op IN ('prepare_publish','publish','prepare_complete','complete','renew','fail') THEN
     IF op IN ('prepare_publish','publish') THEN
       IF cap<>'MANAGE' THEN RETURN '{"error":403}'; END IF;
       IF item.state<>'SUCCEEDED' THEN RETURN '{"error":409}'; END IF;
     ELSE
       IF cap NOT IN ('WORKER','VALIDATOR') OR (item.queue_code='BLIND')<>(cap='VALIDATOR')
         OR item.worker_id IS DISTINCT FROM actor_id THEN RETURN '{"error":403}'; END IF;
       IF item.lease_epoch IS DISTINCT FROM (body->>'epoch')::int THEN RETURN '{"error":409}'; END IF;
       IF item.state<>'RUNNING' AND NOT (op IN ('prepare_complete','complete') AND item.state='SUCCEEDED')
         THEN RETURN '{"error":409}'; END IF;
     END IF;
     SELECT d.* INTO dataset FROM dataset_version d JOIN experiment e ON e.workspace_id=w AND e.version_id=d.id
       WHERE d.workspace_id=w AND e.id=item.experiment_id AND e.approved FOR SHARE OF e,d;
     IF NOT FOUND THEN RETURN '{"error":403}'; END IF;
     SELECT plan_sha, ah.sorted_symbols(symbols) INTO plan, expected_symbols FROM experiment
       WHERE workspace_id=w AND id=item.experiment_id;
     completed_retry:=op IN ('prepare_complete','complete') AND item.state='SUCCEEDED';
     IF credential_until<=clock_timestamp() THEN RETURN '{"error":403}'; END IF;
     IF item.state='RUNNING' AND (item.lease_until IS NULL OR item.lease_until<=clock_timestamp())
       THEN RETURN '{"error":409}'; END IF;
     IF op='renew' THEN
       UPDATE task SET lease_until=clock_timestamp()+interval '60 seconds' WHERE workspace_id=w AND id=tid;
       RETURN jsonb_build_object('id',tid);
     END IF;
     IF item.state='SUCCEEDED' THEN
       SELECT bundle_sha256 INTO sealed_bundle FROM artifact WHERE workspace_id=w AND task_id=tid;
       IF sealed_bundle IS NULL THEN RETURN '{"error":409}'; END IF;
     END IF;
     context:=jsonb_build_object('workspace',w,'epoch',item.lease_epoch,'input',dataset.manifest_sha,
       'plan',plan,'classification',dataset.classification);
     IF op IN ('prepare_complete','prepare_publish') THEN
       RETURN context || jsonb_build_object('bundle',sealed_bundle);
     END IF;
     proof:=body->'proof';
     IF op IN ('complete','publish') THEN
       IF (proof->>'bundle') IS NULL OR proof->>'bundle' !~ '^[0-9a-f]{64}$' THEN RETURN '{"error":400}'; END IF;
       IF (proof - 'bundle') IS DISTINCT FROM context OR
         (sealed_bundle IS NOT NULL AND (proof->>'bundle') IS DISTINCT FROM sealed_bundle)
         THEN RETURN '{"error":409}'; END IF;
     END IF;
     IF op='publish' THEN
       IF credential_until<=clock_timestamp() THEN RETURN '{"error":403}'; END IF;
       INSERT INTO publication(workspace_id,task_id,reviewer) VALUES(w,tid,actor_id) ON CONFLICT DO NOTHING;
       IF NOT FOUND THEN RETURN jsonb_build_object('id',tid); END IF;
     ELSE
       report:=body->'summary';
     IF op='complete' AND (jsonb_typeof(report->'results') IS DISTINCT FROM 'object'
         OR jsonb_typeof(report->'samples') IS DISTINCT FROM 'number'
         OR octet_length(report::text)>65536) THEN RETURN '{"error":400}'; END IF;
     digest:=encode(sha256(convert_to(report::text,'UTF8')),'hex');
     IF completed_retry THEN
       IF EXISTS(SELECT 1 FROM artifact WHERE workspace_id=w AND task_id=tid AND sha256=digest)
         THEN RETURN jsonb_build_object('id',tid); END IF;
       RETURN '{"error":409}';
     END IF;
     IF op='complete' THEN
       IF report->>'input_sha256' IS DISTINCT FROM dataset.manifest_sha
         OR report->>'classification' IS DISTINCT FROM dataset.classification
         OR report->>'experiment' IS DISTINCT FROM 'ALPHA-001' OR report->'verified' IS DISTINCT FROM 'true'::jsonb
         OR NOT (report->'results' ?& expected_symbols)
         OR (SELECT count(*) FROM jsonb_object_keys(report->'results')) <> cardinality(expected_symbols)
         THEN RETURN '{"error":400}'; END IF;
       IF report ? 'symbols' THEN
         IF jsonb_typeof(report->'symbols') IS DISTINCT FROM 'array' THEN RETURN '{"error":400}'; END IF;
         IF (SELECT jsonb_agg(symbol ORDER BY symbol) FROM jsonb_array_elements(report->'symbols') AS symbols(symbol))
             IS DISTINCT FROM (SELECT jsonb_agg(to_jsonb(symbol) ORDER BY to_jsonb(symbol))
                                      FROM unnest(expected_symbols) AS symbols(symbol))
           THEN RETURN '{"error":400}'; END IF;
       END IF;
       IF NOT ah.valid_receipt_metrics(report) THEN RETURN '{"error":400}'; END IF;
       PERFORM ah.safe_summary(report);
     END IF;
     IF credential_until<=clock_timestamp() THEN RETURN '{"error":403}'; END IF;
     UPDATE task SET state=CASE WHEN op='complete' THEN 'SUCCEEDED' ELSE 'FAILED' END,lease_until=null
       WHERE workspace_id=w AND id=tid AND lease_until>clock_timestamp() RETURNING * INTO item;
     IF NOT FOUND THEN RETURN '{"error":409}'; END IF;
     IF op='complete' THEN
       INSERT INTO artifact(workspace_id,task_id,lease_epoch,sha256,summary,bundle_sha256)
         VALUES(w,tid,item.lease_epoch,digest,report,proof->>'bundle');
     END IF;
     UPDATE task_attempt SET ended_at=clock_timestamp(),outcome=item.state
       WHERE workspace_id=w AND task_id=tid AND lease_epoch=item.lease_epoch;
     END IF;
   ELSE RETURN '{"error":403}';
   END IF;
 END IF;
 INSERT INTO audit_event(workspace_id,actor,action,resource_id) VALUES(w,actor_id,op,tid);
 INSERT INTO outbox(workspace_id,task_id,event_type) VALUES(w,tid,op);
 RETURN coalesce(result,jsonb_build_object('id',tid));
END $$;
REVOKE ALL ON FUNCTION ah.request(text,text,jsonb) FROM PUBLIC;
