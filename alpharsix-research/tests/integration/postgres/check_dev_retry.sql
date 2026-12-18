-- Run only in a disposable migrated database; no data files are opened.
BEGIN;
CREATE ROLE alpha_dev_retry_fixture;
GRANT USAGE ON SCHEMA ah TO alpha_dev_retry_fixture;
GRANT EXECUTE ON FUNCTION ah.dev_task_control(text,text,jsonb), ah.request(text,text,jsonb) TO alpha_dev_retry_fixture;
INSERT INTO ah.workspace(id,code) VALUES ('00000000-0000-0000-0000-000000000031','dev-retry-fixture');
INSERT INTO ah.principal(id) VALUES ('00000000-0000-0000-0000-000000000032'),('00000000-0000-0000-0000-000000000033'),
 ('00000000-0000-0000-0000-000000000034');
INSERT INTO ah.membership VALUES
 ('00000000-0000-0000-0000-000000000031','00000000-0000-0000-0000-000000000032','MANAGE'),
 ('00000000-0000-0000-0000-000000000031','00000000-0000-0000-0000-000000000033','WORKER'),
 ('00000000-0000-0000-0000-000000000031','00000000-0000-0000-0000-000000000034','READ');
INSERT INTO ah.credential VALUES
 (repeat('a',64),'00000000-0000-0000-0000-000000000031','00000000-0000-0000-0000-000000000032',clock_timestamp()+interval '10 minutes',false),
 (repeat('b',64),'00000000-0000-0000-0000-000000000031','00000000-0000-0000-0000-000000000033',clock_timestamp()+interval '10 minutes',false),
 (repeat('c',64),'00000000-0000-0000-0000-000000000031','00000000-0000-0000-0000-000000000034',clock_timestamp()+interval '10 minutes',false);
INSERT INTO ah.queue VALUES ('00000000-0000-0000-0000-000000000031','DEV',true),
 ('00000000-0000-0000-0000-000000000031','BLIND',true);
INSERT INTO ah.dataset_version(workspace_id,id,manifest_sha,classification,family_id,start_ms,end_ms) VALUES
 ('00000000-0000-0000-0000-000000000031','00000000-0000-0000-0000-000000000035',repeat('1',64),'TRAIN',gen_random_uuid(),1,2),
 ('00000000-0000-0000-0000-000000000031','00000000-0000-0000-0000-000000000036',repeat('2',64),'HOLDOUT',gen_random_uuid(),3,4);
INSERT INTO ah.experiment(workspace_id,id,version_id,plan_sha,approved,symbols) VALUES
 ('00000000-0000-0000-0000-000000000031','00000000-0000-0000-0000-000000000037','00000000-0000-0000-0000-000000000035',repeat('e',64),true,ARRAY['XAUUSD']),
 ('00000000-0000-0000-0000-000000000031','00000000-0000-0000-0000-000000000038','00000000-0000-0000-0000-000000000036',repeat('e',64),true,ARRAY['XAUUSD']);

SET LOCAL ROLE alpha_dev_retry_fixture;
DO $$
DECLARE
 admin text:=repeat('a',64); wk text:=repeat('b',64); read_key text:=repeat('c',64);
 train text:='00000000-0000-0000-0000-000000000037';
 blind text:='00000000-0000-0000-0000-000000000038';
 tid text; blind_id text; claim jsonb; ref jsonb; proof jsonb; observed jsonb; i int;
BEGIN
 tid:=ah.request(admin,'submit',jsonb_build_object('experiment',train,'key','train-retry-fixture'))->>'id';
 blind_id:=ah.request(admin,'submit',jsonb_build_object('experiment',blind,'key','blind-retry-fixture'))->>'id';
 IF tid IS NULL OR blind_id IS NULL THEN RAISE EXCEPTION 'fixture submission failed'; END IF;
 IF ah.dev_task_control(admin,'retry_lookup',jsonb_build_object('id',blind_id,'epoch',1))->>'error' IS DISTINCT FROM '403'
    OR ah.dev_task_control(read_key,'list','{}')->>'error' IS DISTINCT FROM '403'
 THEN RAISE EXCEPTION 'unauthorized access'; END IF;
 FOR i IN 1..3 LOOP
    claim:=ah.request(wk,'claim','{"queue":"DEV"}');
    IF claim->>'id' IS DISTINCT FROM tid OR (claim->>'epoch')::int IS DISTINCT FROM i THEN RAISE EXCEPTION 'lease not fenced'; END IF;
    ref:=jsonb_build_object('id',tid,'epoch',i);
    IF i>1 AND ah.dev_task_control(wk,'fail',ref || jsonb_build_object('epoch',i-1,'reason','INPUT_INVALID'))->>'error' IS DISTINCT FROM '409'
    THEN RAISE EXCEPTION 'old lease could write failure'; END IF;
    IF ah.dev_task_control(wk,'fail',ref || '{"reason":"some arbitrary text"}')->>'error' IS DISTINCT FROM '400'
    THEN RAISE EXCEPTION 'arbitrary text accepted'; END IF;
    IF ah.dev_task_control(wk,'fail',ref || '{"reason":"ARTIFACT_INVALID"}')->>'id' IS DISTINCT FROM tid
    THEN RAISE EXCEPTION 'failure not recorded'; END IF;
    observed:=ah.dev_task_control(admin,'list','{}');
    IF observed#>>'{tasks,0,failureReason}' IS DISTINCT FROM 'ARTIFACT_INVALID'
       OR jsonb_array_length(observed#>'{tasks,0,retryHistory}') IS DISTINCT FROM i-1
    THEN RAISE EXCEPTION 'failure/history projection wrong'; END IF;
    proof:=ah.dev_task_control(admin,'retry_lookup',ref);
    IF i=3 THEN
       IF proof->>'error' IS DISTINCT FROM '409' OR (observed#>>'{tasks,0,canRetry}')::boolean IS DISTINCT FROM false
       THEN RAISE EXCEPTION 'manual retry budget exceeded'; END IF;
    ELSE
       IF proof->>'input' IS DISTINCT FROM repeat('1',64) THEN RAISE EXCEPTION 'wrong registered input'; END IF;
       IF ah.dev_task_control(admin,'retry',ref || jsonb_build_object('checked',proof || '{"input":"bad"}'))->>'error' IS DISTINCT FROM '409'
       THEN RAISE EXCEPTION 'changed approval proof accepted'; END IF;
       IF ah.dev_task_control(admin,'retry',ref || jsonb_build_object('checked',proof))->>'id' IS DISTINCT FROM tid
       THEN RAISE EXCEPTION 'manual retry refused'; END IF;
       IF ah.dev_task_control(admin,'retry',ref || jsonb_build_object('checked',proof))->>'error' IS DISTINCT FROM '409'
       THEN RAISE EXCEPTION 'duplicate retry accepted'; END IF;
    END IF;
 END LOOP;
END
$$;
RESET ROLE;
DO $$
BEGIN
 IF (SELECT count(*) FROM ah.dev_manual_retry)<>2
    OR (SELECT count(*) FROM ah.task_attempt WHERE failure_code='ARTIFACT_INVALID')<>3
    OR EXISTS(SELECT 1 FROM ah.holdout_use)
 THEN RAISE EXCEPTION 'attempt history missing or HOLDOUT touched'; END IF;
END
$$;
ROLLBACK;
