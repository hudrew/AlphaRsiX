-- Isolated migrated PostgreSQL only; all fixture rows and grants roll back.
BEGIN;
CREATE ROLE factor_browser_fixture;
GRANT USAGE ON SCHEMA ah TO factor_browser_fixture;
GRANT EXECUTE ON FUNCTION ah.factor_train_request(text,text,jsonb) TO factor_browser_fixture;
GRANT EXECUTE ON FUNCTION ah.factor_train_guard(text,text,jsonb) TO factor_browser_fixture;
INSERT INTO ah.workspace(id,code) VALUES ('00000000-0000-0000-0000-000000000001','factor-test'),('00000000-0000-0000-0000-000000000002','factor-other');
INSERT INTO ah.principal(id) VALUES ('00000000-0000-0000-0000-000000000003'),('00000000-0000-0000-0000-000000000004');
INSERT INTO ah.membership VALUES
 ('00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000003','MANAGE'),
 ('00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000004','READ');
INSERT INTO ah.credential VALUES
 (repeat('a',64),'00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000003',clock_timestamp()+interval '1 hour',false),
 (repeat('b',64),'00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000004',clock_timestamp()+interval '1 hour',false);
INSERT INTO ah.queue VALUES ('00000000-0000-0000-0000-000000000001','DEV',true),('00000000-0000-0000-0000-000000000001','BLIND',true);
INSERT INTO ah.dataset_version(workspace_id,id,manifest_sha,classification,family_id,start_ms,end_ms) VALUES
 ('00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000010',repeat('1',64),'TRAIN',gen_random_uuid(),1,2),
 ('00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000011',repeat('2',64),'HOLDOUT',gen_random_uuid(),3,4),
 ('00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000012',repeat('3',64),'SYNTHETIC',gen_random_uuid(),1,2),
 ('00000000-0000-0000-0000-000000000002','00000000-0000-0000-0000-000000000013',repeat('4',64),'TRAIN',gen_random_uuid(),1,2);
INSERT INTO ah.experiment(workspace_id,id,version_id,plan_sha,approved,symbols) VALUES
 ('00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000020','00000000-0000-0000-0000-000000000010',repeat('e',64),true,ARRAY['XAUUSD']),
 ('00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000021','00000000-0000-0000-0000-000000000011',repeat('e',64),true,ARRAY['XAUUSD']),
 ('00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000022','00000000-0000-0000-0000-000000000012',repeat('e',64),true,ARRAY['XAUUSD']),
 ('00000000-0000-0000-0000-000000000002','00000000-0000-0000-0000-000000000023','00000000-0000-0000-0000-000000000013',repeat('e',64),true,ARRAY['XAUUSD']),
 ('00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000024','00000000-0000-0000-0000-000000000010',repeat('f',64),false,ARRAY['XAUUSD']);
SET LOCAL ROLE factor_browser_fixture;
DO $$
DECLARE k text:=repeat('a',64); e text:='00000000-0000-0000-0000-000000000020';
        l jsonb; a jsonb; b jsonb; guarded jsonb; rejected int;
BEGIN
 l:=ah.factor_train_request(k,'list','{}');
 IF jsonb_array_length(l->'registrations') IS DISTINCT FROM 1 OR l#>>'{registrations,0,experiment}' IS DISTINCT FROM e
 THEN RAISE EXCEPTION 'registered TRAIN filter wrong'; END IF;
 IF ah.factor_train_request(repeat('b',64),'list','{}')->>'error' IS DISTINCT FROM '403'
 THEN RAISE EXCEPTION 'READ role should be rejected'; END IF;
 FOR rejected IN 21..24 LOOP
    IF ah.factor_train_request(k,'submit',jsonb_build_object('factor','mtf_01','experiment',
      '00000000-0000-0000-0000-0000000000'||rejected))->>'error' IS DISTINCT FROM '403'
    THEN RAISE EXCEPTION 'unapproved, non-TRAIN or cross-space accepted'; END IF;
 END LOOP;
 IF ah.factor_train_request(k,'submit',jsonb_build_object('factor','custom','experiment',e))->>'error' IS DISTINCT FROM '400'
 THEN RAISE EXCEPTION 'unknown factor accepted'; END IF;
 guarded:=ah.factor_train_guard(k,'lookup',jsonb_build_object('experiment',e));
 IF guarded->>'input' IS DISTINCT FROM repeat('1',64)
    OR guarded->>'plan' IS DISTINCT FROM repeat('e',64)
    OR guarded->'symbols' IS DISTINCT FROM '["XAUUSD"]'::jsonb
 THEN RAISE EXCEPTION 'guard looked up a different registered identity'; END IF;
 IF ah.factor_train_guard(repeat('b',64),'lookup',jsonb_build_object('experiment',e))->>'error' IS DISTINCT FROM '403'
    OR ah.factor_train_guard(k,'lookup',jsonb_build_object('experiment','00000000-0000-0000-0000-000000000021'))->>'error' IS DISTINCT FROM '403'
    OR ah.factor_train_guard(k,'lookup',jsonb_build_object('experiment','00000000-0000-0000-0000-000000000023'))->>'error' IS DISTINCT FROM '403'
 THEN RAISE EXCEPTION 'guard leaked identity outside authorized TRAIN registry'; END IF;
 IF ah.factor_train_guard(k,'submit',jsonb_build_object('experiment',e,'factor','mtf_01','checked',
      guarded || jsonb_build_object('plan',repeat('0',64))))->>'error' IS DISTINCT FROM '409'
 THEN RAISE EXCEPTION 'mismatched preflight allowed submission'; END IF;
 a:=ah.factor_train_guard(k,'submit',jsonb_build_object('factor','mtf_01','experiment',e,'checked',guarded));
 b:=ah.factor_train_guard(k,'submit',jsonb_build_object('factor','rev_01','experiment',e,'checked',guarded));
 IF a->>'id' IS NULL OR a->>'id' IS DISTINCT FROM b->>'id' OR b->>'factor' IS DISTINCT FROM 'rev_01'
 THEN RAISE EXCEPTION 'factor view duplicated task'; END IF;
 l:=ah.factor_train_request(k,'list','{}');
 IF jsonb_array_length(l->'tasks') IS DISTINCT FROM 1 OR l#>>'{tasks,0,id}' IS DISTINCT FROM a->>'id'
 THEN RAISE EXCEPTION 'queued task not retrievable'; END IF;
END
$$;
RESET ROLE;
DO $$
BEGIN
 IF (SELECT count(*) FROM ah.task) <> 1 OR (SELECT count(*) FROM ah.holdout_use) <> 0
 THEN RAISE EXCEPTION 'unexpected tasks or HOLDOUT usage'; END IF;
END
$$;
-- A persisted receipt only exposes the typed statistics, not the report or its digest.
INSERT INTO ah.task_attempt(workspace_id,task_id,lease_epoch,worker_id)
 SELECT workspace_id,id,1,'00000000-0000-0000-0000-000000000003' FROM ah.task;
WITH sample AS (
 SELECT '{"classification":"TRAIN","samples":6,"free_text":"not exposed","results":{"XAUUSD":{"counts":{"A":6,"B":3,"C":2,"D":1},"delta_bc":1.25,"rev":{"rank_ic":0.25}}}}'::jsonb AS doc
)
INSERT INTO ah.artifact(workspace_id,task_id,lease_epoch,sha256,summary,bundle_sha256)
 SELECT workspace_id,id,1,encode(sha256(convert_to(doc::text,'UTF8')),'hex'),doc,repeat('a',64)
 FROM ah.task CROSS JOIN sample;
UPDATE ah.task SET state='SUCCEEDED',lease_epoch=1;
SET LOCAL ROLE factor_browser_fixture;
DO $$
DECLARE r jsonb:=ah.factor_train_request(repeat('a',64),'list','{}');
BEGIN
 IF r#>>'{tasks,0,state}' IS DISTINCT FROM 'SUCCEEDED'
 OR r#>>'{tasks,0,summary,results,XAUUSD,rankIC}' IS DISTINCT FROM '0.25'
 OR r#>>'{tasks,0,summary,results,XAUUSD,delta}' IS DISTINCT FROM '1.25'
 OR r::text LIKE '%not exposed%' THEN RAISE EXCEPTION 'result projection wrong'; END IF;
END
$$;
RESET ROLE;
ROLLBACK;
