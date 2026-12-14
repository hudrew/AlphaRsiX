CREATE TABLE ah.queue(
 workspace_id uuid REFERENCES ah.workspace, code text CHECK(code IN ('DEV','BLIND')),
 enabled boolean NOT NULL DEFAULT false, PRIMARY KEY(workspace_id,code));
CREATE TABLE ah.task(
 workspace_id uuid NOT NULL, id uuid DEFAULT gen_random_uuid(), experiment_id uuid NOT NULL,
 queue_code text NOT NULL, state text NOT NULL DEFAULT 'QUEUED'
 CHECK(state IN ('QUEUED','RUNNING','CANCELLING','CANCELLED','FAILED','SUCCEEDED')),
 worker_id uuid, lease_epoch int NOT NULL DEFAULT 0, lease_until timestamptz,
 available_at timestamptz NOT NULL DEFAULT clock_timestamp(), created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY(workspace_id,id), UNIQUE(workspace_id,experiment_id),
 FOREIGN KEY(workspace_id,queue_code) REFERENCES ah.queue,
 FOREIGN KEY(workspace_id,experiment_id) REFERENCES ah.experiment);
CREATE INDEX task_ready ON ah.task(workspace_id,queue_code,state,available_at,id);
CREATE INDEX task_recent ON ah.task(workspace_id,created_at DESC,id);
CREATE TABLE ah.task_attempt(
 workspace_id uuid, task_id uuid, lease_epoch int, worker_id uuid NOT NULL,
 started_at timestamptz NOT NULL DEFAULT clock_timestamp(), ended_at timestamptz, outcome text,
 PRIMARY KEY(workspace_id,task_id,lease_epoch), FOREIGN KEY(workspace_id,task_id) REFERENCES ah.task);
CREATE TABLE ah.idempotency_record(
 workspace_id uuid, actor uuid, request_key text, experiment_id uuid NOT NULL, task_id uuid NOT NULL,
 PRIMARY KEY(workspace_id,actor,request_key), FOREIGN KEY(workspace_id,task_id) REFERENCES ah.task);
CREATE TABLE ah.artifact(
 workspace_id uuid, task_id uuid, lease_epoch int NOT NULL, sha256 text NOT NULL,
 summary jsonb NOT NULL, PRIMARY KEY(workspace_id,task_id),
 FOREIGN KEY(workspace_id,task_id,lease_epoch) REFERENCES ah.task_attempt);
CREATE TABLE ah.publication(
 workspace_id uuid, task_id uuid, reviewer uuid NOT NULL, published_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY(workspace_id,task_id), FOREIGN KEY(workspace_id,task_id) REFERENCES ah.artifact);
CREATE TABLE ah.outbox(
 id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, workspace_id uuid, task_id uuid, event_type text NOT NULL,
 occurred_at timestamptz NOT NULL DEFAULT clock_timestamp(), delivered_at timestamptz,
 FOREIGN KEY(workspace_id,task_id) REFERENCES ah.task);
CREATE INDEX pending_events ON ah.outbox(workspace_id,id) WHERE delivered_at IS NULL;

-- Project only typed aggregates. No worker-provided free text reaches the UI.
CREATE FUNCTION ah.safe_summary(doc jsonb) RETURNS jsonb LANGUAGE sql IMMUTABLE STRICT AS $$
 SELECT jsonb_build_object('classification',doc->'classification','samples',(doc->>'samples')::int,
 'results',jsonb_object_agg(key,jsonb_build_object(
   'A',(value#>>'{counts,A}')::int,'B',(value#>>'{counts,B}')::int,
   'C',(value#>>'{counts,C}')::int,'D',(value#>>'{counts,D}')::int,
   'coverage',(value->>'coverage')::numeric,'delta',(value->>'delta_bc')::numeric,
   'rankIC',(value#>>'{rev,rank_ic}')::numeric,'holm',(value->>'holm')::numeric)))
 FROM jsonb_each(doc->'results')
$$;

-- Every request runs as one short READ COMMITTED transaction. The runtime role only needs EXECUTE.
CREATE FUNCTION ah.request(fingerprint_in text, op text, body jsonb)
 RETURNS jsonb LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,ah AS $$
DECLARE
 w uuid; actor_id uuid; cap text; q text; eid uuid; tid uuid; key_in text;
 item ah.task; dataset ah.dataset_version; prior ah.idempotency_record;
 result jsonb; report jsonb; digest text; plan text; rec record;
BEGIN
 SELECT c.workspace_id,c.principal_id,m.capability INTO w,actor_id,cap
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
   SELECT plan_sha INTO plan FROM experiment WHERE workspace_id=w AND id=item.experiment_id AND approved FOR SHARE;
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
   result:=jsonb_build_object('id',tid,'epoch',item.lease_epoch,'input',dataset.manifest_sha,'plan',plan);
 ELSE
   tid:=(body->>'id')::uuid;
   SELECT * INTO item FROM task WHERE workspace_id=w AND id=tid FOR UPDATE;
   IF NOT FOUND THEN RETURN '{"error":403}'; END IF;
   IF op='cancel' AND cap='MANAGE' THEN
     IF item.state NOT IN ('QUEUED','RUNNING') THEN RETURN '{"error":409}'; END IF;
     UPDATE task SET state=CASE WHEN state='QUEUED' THEN 'CANCELLED' ELSE 'CANCELLING' END
       WHERE workspace_id=w AND id=tid;
   ELSIF op='publish' AND cap='MANAGE' AND item.state='SUCCEEDED' THEN
     INSERT INTO publication(workspace_id,task_id,reviewer) VALUES(w,tid,actor_id) ON CONFLICT DO NOTHING;
     IF NOT FOUND THEN RETURN jsonb_build_object('id',tid); END IF;
   ELSIF op IN ('renew','complete','fail') AND cap IN ('WORKER','VALIDATOR')
     AND (item.queue_code='BLIND')=(cap='VALIDATOR') AND item.worker_id=actor_id
     AND item.lease_epoch=(body->>'epoch')::int THEN
     report:=body->'summary';
     IF op='complete' THEN
       IF jsonb_typeof(report->'results') IS DISTINCT FROM 'object' OR
          jsonb_typeof(report->'samples') IS DISTINCT FROM 'number' THEN RETURN '{"error":400}'; END IF;
       FOR rec IN SELECT key,value FROM jsonb_each(report->'results') LOOP
         IF rec.key NOT IN ('XAUUSD','USDJPY','GBPJPY','EURUSD')
           OR (rec.value#>>'{counts,A}')::int IS DISTINCT FROM
            ((rec.value#>>'{counts,B}')::int+(rec.value#>>'{counts,C}')::int+(rec.value#>>'{counts,D}')::int)
           OR (rec.value#>>'{counts,A}') IS NULL
           OR least((rec.value#>>'{counts,B}')::int,(rec.value#>>'{counts,C}')::int,(rec.value#>>'{counts,D}')::int)<0
           THEN RETURN '{"error":400}'; END IF;
       END LOOP;
     END IF;
     digest:=encode(sha256(convert_to(report::text,'UTF8')),'hex');
     IF op='complete' AND item.state='SUCCEEDED' AND EXISTS(
        SELECT 1 FROM artifact WHERE workspace_id=w AND task_id=tid AND sha256=digest)
       THEN RETURN jsonb_build_object('id',tid); END IF;
     IF item.state<>'RUNNING' OR item.lease_until<=clock_timestamp() THEN RETURN '{"error":409}'; END IF;
     SELECT d.* INTO dataset FROM dataset_version d JOIN experiment e ON e.workspace_id=w AND e.version_id=d.id
       WHERE d.workspace_id=w AND e.id=item.experiment_id AND e.approved FOR SHARE OF e;
     IF NOT FOUND THEN RETURN '{"error":403}'; END IF;
     IF op='renew' THEN
       UPDATE task SET lease_until=clock_timestamp()+interval '60 seconds' WHERE workspace_id=w AND id=tid;
       RETURN jsonb_build_object('id',tid);
     END IF;
     IF op='complete' THEN
       IF report IS NULL OR length(report::text)>65536 OR report->>'input_sha256' IS DISTINCT FROM dataset.manifest_sha
         OR report->>'classification' IS DISTINCT FROM dataset.classification
         OR report->>'experiment' IS DISTINCT FROM 'ALPHA-001' OR report->'verified' IS DISTINCT FROM 'true'::jsonb
         OR jsonb_typeof(report->'results') IS DISTINCT FROM 'object'
         OR NOT (report->'results' ?& ARRAY['EURUSD','USDJPY','XAUUSD','GBPJPY'])
         THEN RETURN '{"error":400}'; END IF;
       PERFORM ah.safe_summary(report);
       INSERT INTO artifact VALUES(w,tid,item.lease_epoch,digest,report);
     END IF;
     UPDATE task SET state=CASE WHEN op='complete' THEN 'SUCCEEDED' ELSE 'FAILED' END,lease_until=null
       WHERE workspace_id=w AND id=tid RETURNING * INTO item;
     UPDATE task_attempt SET ended_at=clock_timestamp(),outcome=item.state
       WHERE workspace_id=w AND task_id=tid AND lease_epoch=item.lease_epoch;
   ELSE RETURN '{"error":403}';
   END IF;
 END IF;
 INSERT INTO audit_event(workspace_id,actor,action,resource_id) VALUES(w,actor_id,op,tid);
 INSERT INTO outbox(workspace_id,task_id,event_type) VALUES(w,tid,op);
 RETURN coalesce(result,jsonb_build_object('id',tid));
END $$;
REVOKE ALL ON FUNCTION ah.request(text,text,jsonb) FROM PUBLIC;
