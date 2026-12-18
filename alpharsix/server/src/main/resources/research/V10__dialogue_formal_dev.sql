-- Formal dialogue DEV is distinct from both the old research queue and BLIND.
ALTER TABLE ah.membership DROP CONSTRAINT membership_capability_check;
ALTER TABLE ah.membership ADD CONSTRAINT membership_capability_check
    CHECK (capability IN ('READ','MANAGE','WORKER','VALIDATOR','DIALOGUE_WORKER'));

CREATE TABLE ah.dialogue_dev_input (
    workspace_id uuid NOT NULL REFERENCES ah.workspace,
    id uuid NOT NULL DEFAULT gen_random_uuid(),
    manifest_sha text NOT NULL CHECK (manifest_sha ~ '^[0-9a-f]{64}$'),
    plan_sha text NOT NULL CHECK (plan_sha ~ '^[0-9a-f]{64}$'),
    source_sha text NOT NULL CHECK (source_sha ~ '^[0-9a-f]{64}$'),
    baseline_sha text NOT NULL CHECK (baseline_sha ~ '^[0-9a-f]{64}$'),
    cost_sha text NOT NULL CHECK (cost_sha ~ '^[0-9a-f]{64}$'),
    card jsonb NOT NULL CHECK (jsonb_typeof(card)='object'),
    train_from bigint NOT NULL CHECK (train_from > 0 AND train_from % 86400000 = 0),
    train_to bigint NOT NULL CHECK (train_to > train_from AND train_to % 86400000 = 0),
    valid_from bigint NOT NULL CHECK (valid_from >= train_to AND valid_from % 86400000 = 0),
    valid_to bigint NOT NULL CHECK (valid_to > valid_from AND valid_to % 86400000 = 0),
    stage text NOT NULL DEFAULT 'DEV' CHECK (stage='DEV'),
    data_kind text NOT NULL DEFAULT 'ORIGINAL_BID_ASK' CHECK (data_kind='ORIGINAL_BID_ASK'),
    venue text NOT NULL DEFAULT 'Bybit-Live-2' CHECK (venue='Bybit-Live-2'),
    broker_symbol text NOT NULL DEFAULT 'XAUUSD.s' CHECK (broker_symbol='XAUUSD.s'),
    costs_verified boolean NOT NULL CHECK (costs_verified),
    evaluator text NOT NULL DEFAULT 'DIALOGUE_DEV_V1' CHECK (evaluator='DIALOGUE_DEV_V1'),
    approved boolean NOT NULL DEFAULT false,
    PRIMARY KEY(workspace_id,id), UNIQUE(workspace_id,manifest_sha,plan_sha,evaluator)
);
CREATE TABLE ah.dialogue_dev_run (
    workspace_id uuid NOT NULL, id uuid NOT NULL DEFAULT gen_random_uuid(), owner_id uuid NOT NULL,
    input_id uuid NOT NULL, status text NOT NULL DEFAULT 'QUEUED'
        CHECK (status IN ('QUEUED','RUNNING','SUCCEEDED','FAILED','CANCELLED')),
    attempt int NOT NULL DEFAULT 0 CHECK (attempt BETWEEN 0 AND 3),
    reason text CHECK (reason IN ('INPUT_NOT_MOUNTED','INPUT_INVALID','EXECUTION_FAILED','WORKER_EXPIRED','REPORT_INVALID')),
    worker_id uuid, lease_until timestamptz,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(), updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(workspace_id,id), UNIQUE(workspace_id,owner_id,input_id),
    FOREIGN KEY(workspace_id,input_id) REFERENCES ah.dialogue_dev_input,
    FOREIGN KEY(workspace_id,owner_id) REFERENCES ah.membership,
    CHECK ((status='RUNNING' AND worker_id IS NOT NULL AND lease_until IS NOT NULL)
        OR (status<>'RUNNING' AND worker_id IS NULL AND lease_until IS NULL))
);
CREATE INDEX dialogue_dev_claim_index ON ah.dialogue_dev_run(workspace_id,status,created_at,id);
CREATE INDEX dialogue_dev_owner_index ON ah.dialogue_dev_run(workspace_id,owner_id,created_at DESC,id);
CREATE TABLE ah.dialogue_dev_attempt (
    workspace_id uuid NOT NULL, run_id uuid NOT NULL, attempt int NOT NULL, worker_id uuid NOT NULL,
    started_at timestamptz NOT NULL DEFAULT clock_timestamp(), ended_at timestamptz, outcome text,
    PRIMARY KEY(workspace_id,run_id,attempt),
    FOREIGN KEY(workspace_id,run_id) REFERENCES ah.dialogue_dev_run
);
CREATE TABLE ah.dialogue_dev_request_key (
    workspace_id uuid NOT NULL, actor uuid NOT NULL, request_key text NOT NULL, run_id uuid NOT NULL,
    PRIMARY KEY(workspace_id,actor,request_key),
    FOREIGN KEY(workspace_id,run_id) REFERENCES ah.dialogue_dev_run
);
CREATE TABLE ah.dialogue_dev_report (
    workspace_id uuid NOT NULL, run_id uuid NOT NULL, attempt int NOT NULL,
    report_sha text NOT NULL CHECK (report_sha ~ '^[0-9a-f]{64}$'), summary jsonb NOT NULL,
    PRIMARY KEY(workspace_id,run_id),
    FOREIGN KEY(workspace_id,run_id,attempt) REFERENCES ah.dialogue_dev_attempt
);

CREATE FUNCTION ah.dialogue_dev_input_immutable() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,ah,pg_temp AS $$
BEGIN
 IF TG_OP='DELETE' OR (to_jsonb(NEW)-'approved') IS DISTINCT FROM (to_jsonb(OLD)-'approved')
 THEN RAISE EXCEPTION 'frozen dialogue DEV input is immutable'; END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER dialogue_dev_freeze BEFORE UPDATE OR DELETE ON ah.dialogue_dev_input
 FOR EACH ROW EXECUTE FUNCTION ah.dialogue_dev_input_immutable();

-- Project only known card fields. Never echo arbitrary JSON stored by the registrar.
CREATE FUNCTION ah.dialogue_dev_card(doc jsonb) RETURNS jsonb LANGUAGE sql IMMUTABLE STRICT
 SET search_path=pg_catalog,ah,pg_temp AS $$
 SELECT jsonb_build_object('symbol','XAUUSD.s','direction','BOTH','priceLevelMode','RANGE_15M',
 'observationSeconds',(doc->>'observationSeconds')::int,'outcomeSeconds',(doc->>'outcomeSeconds')::int,
 'thresholdMinUsd',(doc->>'thresholdMinUsd')::numeric,'thresholdStepUsd',(doc->>'thresholdStepUsd')::numeric,
 'thresholdMaxUsd',(doc->>'thresholdMaxUsd')::numeric,'quoteAgeMs',(doc->>'quoteAgeMs')::int,
 'delayMs',(doc->>'delayMs')::int,'commissionUsd',(doc->>'commissionUsd')::numeric,
 'slippageUsd',(doc->>'slippageUsd')::numeric)
$$;

CREATE FUNCTION ah.dialogue_dev_score(doc jsonb) RETURNS jsonb LANGUAGE plpgsql IMMUTABLE
 SET search_path=pg_catalog,ah,pg_temp AS $$
DECLARE k text; v numeric; answer jsonb := '{}';
BEGIN
 IF doc IS NULL OR doc='null'::jsonb THEN RETURN NULL; END IF;
 IF jsonb_typeof(doc) IS DISTINCT FROM 'object' THEN RAISE EXCEPTION 'invalid score shape'; END IF;
 FOREACH k IN ARRAY ARRAY['utcDays','opportunities','ordinaryAccepted','candidateAccepted',
                          'ordinaryAcceptedDays','candidateAcceptedDays'] LOOP
   IF jsonb_typeof(doc->k) IS DISTINCT FROM 'number' THEN RAISE EXCEPTION 'invalid score count'; END IF;
   v:=(doc->>k)::numeric;
   IF v<0 OR v>100000 OR v<>trunc(v) THEN RAISE EXCEPTION 'invalid score count'; END IF;
   answer:=answer||jsonb_build_object(k,v);
 END LOOP;
 IF (answer->>'candidateAccepted')::int > (answer->>'opportunities')::int
   OR (answer->>'ordinaryAccepted')::int > (answer->>'opportunities')::int
   OR (answer->>'candidateAcceptedDays')::int > (answer->>'utcDays')::int
   OR (answer->>'ordinaryAcceptedDays')::int > (answer->>'utcDays')::int
 THEN RAISE EXCEPTION 'inconsistent score counts'; END IF;
 FOREACH k IN ARRAY ARRAY['baselineMeanUsd','ordinaryMeanUsd','candidateMeanUsd','lowerVsBaselineUsd','lowerVsOrdinaryUsd'] LOOP
   IF k IN ('lowerVsBaselineUsd','lowerVsOrdinaryUsd') AND (doc->k IS NULL OR doc->k='null'::jsonb) THEN
     answer:=answer||jsonb_build_object(k,NULL);
   ELSE
     IF jsonb_typeof(doc->k) IS DISTINCT FROM 'number' THEN RAISE EXCEPTION 'invalid score return'; END IF;
     v:=(doc->>k)::numeric;
     IF abs(v)>100000000 THEN RAISE EXCEPTION 'invalid score return'; END IF;
     answer:=answer||jsonb_build_object(k,v);
   END IF;
 END LOOP;
 RETURN answer;
END $$;

CREATE FUNCTION ah.dialogue_dev_projection(item ah.dialogue_dev_run) RETURNS jsonb LANGUAGE sql VOLATILE
 SET search_path=pg_catalog,ah,pg_temp AS $$
 SELECT jsonb_build_object( 'id',item.id,'inputId',item.input_id,'status',CASE
   WHEN item.status='RUNNING' AND item.lease_until<=clock_timestamp() THEN 'FAILED' ELSE item.status END,
  'attempt',item.attempt,'reasonCode',CASE
   WHEN item.status='RUNNING' AND item.lease_until<=clock_timestamp() THEN 'WORKER_EXPIRED' ELSE item.reason END,'createdAt',item.created_at,'updatedAt',item.updated_at,
 'result',(SELECT CASE WHEN i.approved THEN d.summary END
     FROM dialogue_dev_report d JOIN dialogue_dev_input i
       ON i.workspace_id=item.workspace_id AND i.id=item.input_id
     WHERE d.workspace_id=item.workspace_id AND d.run_id=item.id))
$$;

CREATE FUNCTION ah.dialogue_dev_request(fingerprint_in text, op text, body jsonb)
RETURNS jsonb LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,ah,pg_temp AS $$
DECLARE w uuid; actor_id uuid; cap text; tid uuid; eid uuid; request_key_in text;
 row_run ah.dialogue_dev_run; old ah.dialogue_dev_run; input ah.dialogue_dev_input;
 evidence jsonb; candidate jsonb; summary jsonb; projected jsonb; digest text; verdict text; code text;
 next_attempt int;
BEGIN
 SELECT c.workspace_id,c.principal_id,m.capability INTO w,actor_id,cap
 FROM credential c JOIN membership m USING(workspace_id,principal_id) JOIN principal p ON p.id=c.principal_id
 WHERE c.fingerprint=fingerprint_in AND NOT c.revoked AND c.expires_at>clock_timestamp() AND p.enabled
 FOR SHARE OF c,m,p;
 IF NOT FOUND THEN RETURN '{"error":403}'; END IF;
 IF op IS NULL OR body IS NULL OR jsonb_typeof(body)<>'object' OR length(body::text)>22000
   THEN RETURN '{"error":400}'; END IF;
 IF cap='MANAGE' AND op IN ('readiness','list','find','submit','cancel','retry') THEN
   IF op='readiness' THEN
     SELECT jsonb_agg(v) INTO projected FROM (
       SELECT jsonb_build_object('id',i.id,'label','XAUUSD 秒级波动延续','planSha256',i.plan_sha,
         'evidenceSha256',i.manifest_sha,'venue',i.venue,'brokerSymbol',i.broker_symbol,'card',ah.dialogue_dev_card(i.card),
         'train',jsonb_build_object('fromUtcMs',i.train_from,'toUtcMs',i.train_to),
         'validation',jsonb_build_object('fromUtcMs',i.valid_from,'toUtcMs',i.valid_to),
         'costsVerified',i.costs_verified,'evaluatorVersion',i.evaluator) v
       FROM dialogue_dev_input i WHERE i.workspace_id=w AND i.approved ORDER BY i.id LIMIT 50
     ) j;
     IF NOT EXISTS(SELECT 1 FROM queue q WHERE q.workspace_id=w AND q.code='DEV' AND q.enabled)
       THEN RETURN '{"available":false,"reasonCode":"DEV_QUEUE_DISABLED","inputs":[]}'; END IF;
     IF projected IS NULL THEN RETURN '{"available":false,"reasonCode":"DEV_NO_APPROVED_INPUT","inputs":[]}'; END IF;
     RETURN jsonb_build_object('available',true,'reasonCode','READY','inputs',projected);
   END IF;
   IF op='list' THEN
     SELECT jsonb_agg(j.v) INTO projected FROM (
       SELECT ah.dialogue_dev_projection(r) v FROM dialogue_dev_run r
       WHERE r.workspace_id=w AND r.owner_id=actor_id ORDER BY r.created_at DESC,r.id LIMIT 50
     ) j;
     RETURN jsonb_build_object('runs',coalesce(projected,'[]'::jsonb));
   END IF;
   IF op='submit' THEN
     eid:=(body->>'inputId')::uuid;
     request_key_in:=body->>'idempotencyKey';
     IF request_key_in IS NULL OR request_key_in !~ '^[a-zA-Z0-9_-]{8,100}$'
       OR body->'confirmation' IS DISTINCT FROM 'true'::jsonb THEN RETURN '{"error":400}'; END IF;
     PERFORM pg_advisory_xact_lock(hashtextextended(w::text||':'||actor_id::text||':'||request_key_in,29));
     SELECT r.* INTO old FROM dialogue_dev_request_key k JOIN dialogue_dev_run r
       ON r.workspace_id=k.workspace_id AND r.id=k.run_id
       WHERE k.workspace_id=w AND k.actor=actor_id AND k.request_key=request_key_in;
     IF FOUND THEN
       IF old.input_id<>eid THEN RETURN '{"error":409}'; END IF;
       RETURN ah.dialogue_dev_projection(old);
     END IF;
     PERFORM 1 FROM queue q WHERE q.workspace_id=w AND q.code='DEV' AND q.enabled FOR SHARE OF q;
     IF NOT FOUND THEN RETURN '{"error":409,"reasonCode":"DEV_QUEUE_DISABLED"}'; END IF;
     PERFORM 1 FROM dialogue_dev_input i WHERE i.workspace_id=w AND i.id=eid AND i.approved FOR SHARE OF i;
     IF NOT FOUND THEN RETURN '{"error":409,"reasonCode":"DEV_NO_APPROVED_INPUT"}'; END IF;
     INSERT INTO dialogue_dev_run(workspace_id,owner_id,input_id) VALUES(w,actor_id,eid)
       ON CONFLICT (workspace_id,owner_id,input_id) DO NOTHING RETURNING * INTO row_run;
     IF NOT FOUND THEN
       SELECT r.* INTO row_run FROM dialogue_dev_run r WHERE r.workspace_id=w AND r.owner_id=actor_id AND r.input_id=eid;
     ELSE
       INSERT INTO audit_event(workspace_id,actor,action,resource_id) VALUES(w,actor_id,'dialogue-dev-submit',row_run.id);
     END IF;
     INSERT INTO dialogue_dev_request_key VALUES(w,actor_id,request_key_in,row_run.id);
     RETURN ah.dialogue_dev_projection(row_run);
   END IF;
   tid:=(body->>'id')::uuid;
   IF op='find' THEN
     SELECT r.* INTO row_run FROM dialogue_dev_run r WHERE r.workspace_id=w AND r.id=tid AND r.owner_id=actor_id;
     IF NOT FOUND THEN RETURN '{"error":404}'; END IF;
     RETURN ah.dialogue_dev_projection(row_run);
   END IF;
   IF op='retry' THEN
     PERFORM 1 FROM queue q WHERE q.workspace_id=w AND q.code='DEV' AND q.enabled FOR SHARE OF q;
     IF NOT FOUND THEN RETURN '{"error":409,"reasonCode":"DEV_QUEUE_DISABLED"}'; END IF;
   END IF;
   SELECT r.* INTO row_run FROM dialogue_dev_run r WHERE r.workspace_id=w AND r.id=tid AND r.owner_id=actor_id FOR UPDATE;
   IF NOT FOUND THEN RETURN '{"error":404}'; END IF;
   IF op='cancel' THEN
     IF row_run.status='CANCELLED' THEN RETURN ah.dialogue_dev_projection(row_run); END IF;
     IF row_run.status NOT IN ('QUEUED','RUNNING') THEN RETURN '{"error":409}'; END IF;
     UPDATE dialogue_dev_attempt a SET ended_at=clock_timestamp(), outcome='CANCELLED'
       WHERE a.workspace_id=w AND a.run_id=tid AND a.attempt=row_run.attempt AND a.ended_at IS NULL;
     UPDATE dialogue_dev_run r SET status='CANCELLED',reason=NULL,worker_id=NULL,lease_until=NULL,updated_at=clock_timestamp()
       WHERE r.workspace_id=w AND r.id=tid RETURNING * INTO row_run;
   ELSE
     IF row_run.status='RUNNING' AND row_run.lease_until<=clock_timestamp() THEN
       UPDATE dialogue_dev_attempt a SET ended_at=clock_timestamp(),outcome='EXPIRED'
         WHERE a.workspace_id=w AND a.run_id=tid AND a.attempt=row_run.attempt;
       UPDATE dialogue_dev_run r SET status='FAILED',reason='WORKER_EXPIRED',updated_at=clock_timestamp(),
         worker_id=NULL,lease_until=NULL WHERE r.workspace_id=w AND r.id=tid RETURNING * INTO row_run;
       INSERT INTO audit_event(workspace_id,actor,action,resource_id) VALUES(w,actor_id,'dialogue-dev-lease-expired',tid);
     END IF;
     IF row_run.status<>'FAILED' OR row_run.attempt>=3 OR row_run.attempt IS DISTINCT FROM (body->>'attempt')::int
       THEN RETURN '{"error":409}'; END IF;
     PERFORM 1 FROM dialogue_dev_input i WHERE i.workspace_id=w AND i.id=row_run.input_id AND i.approved FOR SHARE OF i;
     IF NOT FOUND THEN RETURN '{"error":409,"reasonCode":"DEV_NO_APPROVED_INPUT"}'; END IF;
     UPDATE dialogue_dev_run r SET status='QUEUED',reason=NULL,updated_at=clock_timestamp()
       WHERE r.workspace_id=w AND r.id=tid RETURNING * INTO row_run;
   END IF;
   INSERT INTO audit_event(workspace_id,actor,action,resource_id) VALUES(w,actor_id,'dialogue-dev-'||op,tid);
   RETURN ah.dialogue_dev_projection(row_run);
 END IF;

 IF cap<>'DIALOGUE_WORKER' OR op NOT IN ('claim','complete','fail') THEN RETURN '{"error":403}'; END IF;
 PERFORM 1 FROM queue q WHERE q.workspace_id=w AND q.code='DEV' AND q.enabled FOR SHARE OF q;
 IF NOT FOUND THEN RETURN '{"error":403}'; END IF;
 IF op='claim' THEN
   PERFORM pg_advisory_xact_lock(hashtextextended(w::text,30));
   FOR old IN SELECT r.* FROM dialogue_dev_run r WHERE r.workspace_id=w AND r.status='RUNNING'
     AND r.lease_until<=clock_timestamp() FOR UPDATE LOOP
     UPDATE dialogue_dev_attempt a SET ended_at=clock_timestamp(),outcome='EXPIRED'
       WHERE a.workspace_id=w AND a.run_id=old.id AND a.attempt=old.attempt;
     UPDATE dialogue_dev_run r SET status='FAILED',reason='WORKER_EXPIRED',updated_at=clock_timestamp(),
       worker_id=NULL,lease_until=NULL WHERE r.workspace_id=w AND r.id=old.id;
     INSERT INTO audit_event(workspace_id,actor,action,resource_id) VALUES(w,actor_id,'dialogue-dev-lease-expired',old.id);
   END LOOP;
   IF EXISTS(SELECT 1 FROM dialogue_dev_run r WHERE r.workspace_id=w AND r.status='RUNNING') THEN RETURN '{}'; END IF;
   SELECT r.* INTO row_run FROM dialogue_dev_run r JOIN dialogue_dev_input i
     ON i.workspace_id=r.workspace_id AND i.id=r.input_id AND i.approved
     JOIN membership m ON m.workspace_id=r.workspace_id AND m.principal_id=r.owner_id AND m.capability='MANAGE'
     JOIN principal p ON p.id=r.owner_id AND p.enabled
     WHERE r.workspace_id=w AND r.status='QUEUED' AND r.attempt<3
     ORDER BY r.created_at,r.id LIMIT 1 FOR UPDATE OF r SKIP LOCKED;
   IF NOT FOUND THEN RETURN '{}'; END IF;
   SELECT i.* INTO input FROM dialogue_dev_input i WHERE i.workspace_id=w AND i.id=row_run.input_id AND i.approved FOR SHARE OF i;
   IF NOT FOUND THEN RETURN '{}'; END IF;
   next_attempt:=row_run.attempt+1;
   UPDATE dialogue_dev_run r SET status='RUNNING',attempt=next_attempt,worker_id=actor_id,
     lease_until=clock_timestamp()+interval '5 minutes',updated_at=clock_timestamp()
     WHERE r.workspace_id=w AND r.id=row_run.id;
   INSERT INTO dialogue_dev_attempt(workspace_id,run_id,attempt,worker_id) VALUES(w,row_run.id,next_attempt,actor_id);
   INSERT INTO audit_event(workspace_id,actor,action,resource_id) VALUES(w,actor_id,'dialogue-dev-claim',row_run.id);
   RETURN jsonb_build_object('id',row_run.id,'attempt',next_attempt,'inputId',input.id,
     'evidenceSha256',input.manifest_sha,'planSha256',input.plan_sha,'sourceSha256',input.source_sha,
     'baselineSha256',input.baseline_sha,'costSha256',input.cost_sha,'evaluatorVersion',input.evaluator,
     'card',ah.dialogue_dev_card(input.card),
     'train',jsonb_build_object('fromUtcMs',input.train_from,'toUtcMs',input.train_to),
     'validation',jsonb_build_object('fromUtcMs',input.valid_from,'toUtcMs',input.valid_to));
 END IF;
 tid:=(body->>'id')::uuid;
 SELECT r.* INTO row_run FROM dialogue_dev_run r WHERE r.workspace_id=w AND r.id=tid FOR UPDATE;
 IF NOT FOUND OR row_run.worker_id IS DISTINCT FROM actor_id OR row_run.attempt IS DISTINCT FROM (body->>'attempt')::int
   THEN RETURN '{"error":403}'; END IF;
 IF row_run.status<>'RUNNING' OR row_run.lease_until<=clock_timestamp() THEN RETURN '{"error":409}'; END IF;
 SELECT i.* INTO input FROM dialogue_dev_input i WHERE i.workspace_id=w AND i.id=row_run.input_id AND i.approved FOR SHARE OF i;
 IF NOT FOUND THEN RETURN '{"error":409}'; END IF;
 PERFORM 1 FROM membership m JOIN principal p ON p.id=m.principal_id
   WHERE m.workspace_id=w AND m.principal_id=row_run.owner_id AND m.capability='MANAGE' AND p.enabled FOR SHARE OF m,p;
 IF NOT FOUND THEN RETURN '{"error":409}'; END IF;
 IF op='fail' THEN
   code:=body->>'reason';
   IF code IS NULL OR code NOT IN ('INPUT_NOT_MOUNTED','INPUT_INVALID','EXECUTION_FAILED','REPORT_INVALID')
      THEN RETURN '{"error":400}'; END IF;
 ELSE
   evidence:=body->'report';
   digest:=evidence->>'reportSha256';
   verdict:=evidence->>'verdict';
   IF evidence IS NULL OR length(evidence::text)>20000 OR digest IS NULL OR digest !~ '^[0-9a-f]{64}$'
    OR verdict IS NULL OR verdict NOT IN ('INSUFFICIENT_EVIDENCE','INCONCLUSIVE','REVIEW_CANDIDATE')
    OR evidence->>'stage' IS DISTINCT FROM 'DEV' OR evidence->>'evaluatorVersion' IS DISTINCT FROM input.evaluator
    OR evidence->>'evidenceSha256' IS DISTINCT FROM input.manifest_sha OR evidence->>'planSha256' IS DISTINCT FROM input.plan_sha
    OR evidence->>'sourceSha256' IS DISTINCT FROM input.source_sha OR evidence->>'baselineSha256' IS DISTINCT FROM input.baseline_sha
    OR evidence->>'costSha256' IS DISTINCT FROM input.cost_sha THEN RETURN '{"error":400}'; END IF;
   BEGIN
     candidate:=evidence->'candidate';
     IF candidate IS NOT NULL AND candidate<>'null'::jsonb THEN
       IF jsonb_typeof(candidate->'thresholdUsd') IS DISTINCT FROM 'number'
          OR coalesce(candidate->>'band','') NOT IN ('LOW','MID','HIGH')
          OR (candidate->>'thresholdUsd')::numeric NOT BETWEEN 0.01 AND 100
       THEN RETURN '{"error":400}'; END IF;
       candidate:=jsonb_build_object('band',candidate->>'band','thresholdUsd',(candidate->>'thresholdUsd')::numeric);
     END IF;
     summary:=jsonb_build_object('stage','DEV','verdict',verdict,'reportSha256',digest,
       'evaluatorVersion',input.evaluator,'evidenceSha256',input.manifest_sha,'planSha256',input.plan_sha,
       'sourceSha256',input.source_sha,'baselineSha256',input.baseline_sha,'costSha256',input.cost_sha,
       'candidate',candidate,'training',ah.dialogue_dev_score(evidence->'training'),
       'validation',ah.dialogue_dev_score(evidence->'validation'));
     IF verdict='REVIEW_CANDIDATE' AND
       (coalesce(candidate,'null'::jsonb)='null'::jsonb OR summary->'training'='null'::jsonb OR summary->'validation'='null'::jsonb)
       THEN RETURN '{"error":400}'; END IF;
   EXCEPTION WHEN raise_exception OR invalid_text_representation OR numeric_value_out_of_range THEN
     RETURN '{"error":400}';
   END;
   INSERT INTO dialogue_dev_report VALUES(w,tid,row_run.attempt,digest,summary);
 END IF;
 UPDATE dialogue_dev_run r SET status=CASE WHEN op='fail' THEN 'FAILED' ELSE 'SUCCEEDED' END,reason=code,
   worker_id=NULL,lease_until=NULL,updated_at=clock_timestamp()
   WHERE r.workspace_id=w AND r.id=tid RETURNING * INTO row_run;
 UPDATE dialogue_dev_attempt a SET ended_at=clock_timestamp(),outcome=row_run.status
   WHERE a.workspace_id=w AND a.run_id=tid AND a.attempt=row_run.attempt;
 INSERT INTO audit_event(workspace_id,actor,action,resource_id) VALUES(w,actor_id,'dialogue-dev-'||op,tid);
 RETURN jsonb_build_object('id',tid,'status',row_run.status);
END $$;

REVOKE ALL ON FUNCTION ah.dialogue_dev_request(text,text,jsonb) FROM PUBLIC;
REVOKE ALL ON FUNCTION ah.dialogue_dev_projection(ah.dialogue_dev_run) FROM PUBLIC;
REVOKE ALL ON FUNCTION ah.dialogue_dev_card(jsonb), ah.dialogue_dev_score(jsonb),
    ah.dialogue_dev_input_immutable() FROM PUBLIC;
REVOKE ALL ON ah.dialogue_dev_input, ah.dialogue_dev_run, ah.dialogue_dev_attempt,
    ah.dialogue_dev_request_key, ah.dialogue_dev_report FROM PUBLIC;
-- Isolated HTTP and dedicated DEV worker login roles: GRANT USAGE ON SCHEMA ah;
-- GRANT EXECUTE ON FUNCTION ah.dialogue_dev_request(text,text,jsonb); no direct table grants.
