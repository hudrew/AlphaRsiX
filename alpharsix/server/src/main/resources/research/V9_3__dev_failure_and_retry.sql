-- Keep task identity, attempts, artifacts and HOLDOUT rules unchanged. A DEV rerun is a new fenced attempt.
ALTER TABLE ah.task_attempt ADD COLUMN failure_code text CHECK (failure_code IN
 ('INPUT_NOT_MOUNTED','INPUT_INVALID','STAGING_UNAVAILABLE','RECONCILIATION_TIMEOUT',
  'RECONCILIATION_FAILED','ARTIFACT_INVALID'));

CREATE TABLE ah.dev_manual_retry (
 workspace_id uuid NOT NULL,
 task_id uuid NOT NULL,
 seq int NOT NULL CHECK(seq BETWEEN 1 AND 2),
 prior_epoch int NOT NULL CHECK(prior_epoch > 0),
 prior_failure text NOT NULL,
 requested_by uuid NOT NULL REFERENCES ah.principal,
 requested_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY(workspace_id,task_id,seq),
 UNIQUE(workspace_id,task_id,prior_epoch),
 FOREIGN KEY (workspace_id,task_id,prior_epoch) REFERENCES ah.task_attempt(workspace_id,task_id,lease_epoch)
);
REVOKE ALL ON TABLE ah.dev_manual_retry FROM PUBLIC;

CREATE FUNCTION ah.dev_task_control(fingerprint_in text, op text, body jsonb)
RETURNS jsonb LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,ah AS $$
DECLARE
 w uuid; actor uuid; cap text; tid uuid; epoch int; reason text; item ah.task;
 response jsonb; identity_doc jsonb; n int; history jsonb;
BEGIN
 SELECT c.workspace_id,c.principal_id,m.capability INTO w,actor,cap
 FROM credential c JOIN membership m USING (workspace_id,principal_id) JOIN principal p ON p.id=c.principal_id
 WHERE c.fingerprint=fingerprint_in AND NOT c.revoked AND c.expires_at>clock_timestamp() AND p.enabled
 FOR SHARE OF c,m,p;
 IF NOT FOUND THEN RETURN '{"error":403}'; END IF;
 IF op='fail' THEN
    IF cap<>'WORKER' THEN RETURN '{"error":403}'; END IF;
    tid:=(body->>'id')::uuid; epoch:=(body->>'epoch')::int; reason:=body->>'reason';
    IF reason IS NULL OR reason NOT IN ('INPUT_NOT_MOUNTED','INPUT_INVALID','STAGING_UNAVAILABLE',
       'RECONCILIATION_TIMEOUT','RECONCILIATION_FAILED','ARTIFACT_INVALID') THEN RETURN '{"error":400}'; END IF;
    SELECT * INTO item FROM task t WHERE t.workspace_id=w AND t.id=tid AND t.queue_code='DEV'
         AND t.worker_id=actor FOR UPDATE;
    IF NOT FOUND THEN RETURN '{"error":403}'; END IF;
    IF item.lease_epoch IS DISTINCT FROM epoch THEN RETURN '{"error":409}'; END IF;
    response:=ah.request(fingerprint_in,'fail',body - 'reason');
    IF response ? 'error' THEN RETURN response; END IF;
    UPDATE task_attempt a SET failure_code=reason WHERE a.workspace_id=w AND a.task_id=tid AND a.lease_epoch=epoch;
    IF NOT FOUND THEN RAISE EXCEPTION 'DEV attempt missing'; END IF;
    RETURN response;
 END IF;

 IF cap<>'MANAGE' THEN RETURN '{"error":403}'; END IF;
 IF op='list' THEN
    response:=ah.factor_train_request(fingerprint_in,'list','{}');
    IF response ? 'error' THEN RETURN response; END IF;
    SELECT coalesce(jsonb_agg(x.row_data || jsonb_build_object(
        'epoch',t.lease_epoch,
        'failureReason',CASE WHEN t.state='FAILED' THEN
            coalesce(a.failure_code,CASE WHEN a.outcome='EXPIRED' THEN 'LEASE_EXPIRED' ELSE 'UNKNOWN' END) END,
        'retryHistory',coalesce(h.history,'[]'::jsonb),
        'canRetry',t.state='FAILED' AND a.task_id IS NOT NULL AND coalesce(h.n,0)<2
                   AND coalesce((response->>'queueEnabled')::boolean,false)
                   AND NOT EXISTS (SELECT 1 FROM artifact z WHERE z.workspace_id=w AND z.task_id=t.id)
       ) ORDER BY x.ord),'[]'::jsonb) INTO history
    FROM jsonb_array_elements(response->'tasks') WITH ORDINALITY x(row_data,ord)
    JOIN task t ON t.workspace_id=w AND t.id=(x.row_data->>'id')::uuid
    LEFT JOIN task_attempt a ON a.workspace_id=w AND a.task_id=t.id AND a.lease_epoch=t.lease_epoch
    LEFT JOIN LATERAL (SELECT count(*) n, jsonb_agg(jsonb_build_object('seq',r.seq,'priorEpoch',r.prior_epoch,
        'reason',r.prior_failure,'requestedAt',r.requested_at) ORDER BY r.seq) history
      FROM dev_manual_retry r WHERE r.workspace_id=w AND r.task_id=t.id) h ON true;
    RETURN jsonb_set(response,'{tasks}',history);
 END IF;

 IF op IS NULL OR op NOT IN ('retry_lookup','retry') THEN RETURN '{"error":400}'; END IF;
 tid:=(body->>'id')::uuid; epoch:=(body->>'epoch')::int;
 IF tid IS NULL OR epoch IS NULL OR epoch<=0 THEN RETURN '{"error":400}'; END IF;
 -- Match the existing claim lock order: queue, then task.
 IF op='retry' THEN
    PERFORM 1 FROM queue WHERE workspace_id=w AND code='DEV' AND enabled FOR UPDATE;
    IF NOT FOUND THEN RETURN '{"error":409}'; END IF;
 END IF;
 SELECT * INTO item FROM task t WHERE t.workspace_id=w AND t.id=tid AND t.queue_code='DEV' FOR UPDATE;
 IF NOT FOUND THEN RETURN '{"error":403}'; END IF;
 identity_doc:=ah.factor_train_guard(fingerprint_in,'lookup',jsonb_build_object('experiment',item.experiment_id));
 IF identity_doc ? 'error' THEN RETURN identity_doc; END IF;
 IF item.state<>'FAILED' OR item.lease_epoch<>epoch
    OR EXISTS (SELECT 1 FROM artifact z WHERE z.workspace_id=w AND z.task_id=tid) THEN RETURN '{"error":409}'; END IF;
 SELECT coalesce(a.failure_code,CASE WHEN a.outcome='EXPIRED' THEN 'LEASE_EXPIRED' ELSE 'UNKNOWN' END)
 INTO reason FROM task_attempt a WHERE a.workspace_id=w AND a.task_id=tid AND a.lease_epoch=epoch;
 IF NOT FOUND THEN RETURN '{"error":409}'; END IF;
 SELECT count(*) INTO n FROM dev_manual_retry r WHERE r.workspace_id=w AND r.task_id=tid;
 IF n>=2 THEN RETURN '{"error":409}'; END IF;
 IF op='retry_lookup' THEN RETURN identity_doc; END IF;
 IF body->'checked' IS DISTINCT FROM identity_doc THEN RETURN '{"error":409}'; END IF;
 INSERT INTO dev_manual_retry(workspace_id,task_id,seq,prior_epoch,prior_failure,requested_by)
 VALUES(w,tid,n+1,epoch,reason,actor);
 UPDATE task SET state='QUEUED',available_at=clock_timestamp(),worker_id=null,lease_until=null
 WHERE workspace_id=w AND id=tid;
 INSERT INTO audit_event(workspace_id,actor,action,resource_id) VALUES(w,actor,'dev_retry',tid);
 INSERT INTO outbox(workspace_id,task_id,event_type) VALUES(w,tid,'dev_retry');
 RETURN jsonb_build_object('id',tid,'retryNumber',n+1);
EXCEPTION WHEN invalid_text_representation OR numeric_value_out_of_range THEN RETURN '{"error":400}';
END
$$;
REVOKE ALL ON FUNCTION ah.dev_task_control(text,text,jsonb) FROM PUBLIC;
