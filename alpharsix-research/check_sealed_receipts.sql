-- Disposable synthetic database only. Roll fixtures back after exercising independent review and publication.
BEGIN;
DO $test$
DECLARE
  w uuid:=gen_random_uuid(); f uuid:=gen_random_uuid(); manager uuid:=gen_random_uuid();
  worker uuid:=gen_random_uuid(); other_worker uuid:=gen_random_uuid(); reader uuid:=gen_random_uuid();
  viewer text:=repeat('d',64);
  mgr text:=repeat('a',64); wrk text:=repeat('b',64); other_key text:=repeat('c',64);
  v uuid; e uuid; t uuid; s uuid; ticket uuid; item text; mode text;
  lease jsonb; doc jsonb; got jsonb; inventory jsonb; proof jsonb; raw bytea; digest text;
BEGIN
 CREATE ROLE alpha_sealed_http_test;
 GRANT USAGE ON SCHEMA ah TO alpha_sealed_http_test;
 GRANT EXECUTE ON FUNCTION ah.request(text,text,jsonb) TO alpha_sealed_http_test;
 IF has_function_privilege('alpha_sealed_http_test','ah.prepare_sealed_receipt(text,uuid,integer,uuid,jsonb)','EXECUTE')
 OR has_function_privilege('alpha_sealed_http_test','ah.finalize_sealed_receipt(text,uuid,uuid,bytea)','EXECUTE')
 OR has_table_privilege('alpha_sealed_http_test','ah.sealed_receipt_ticket','INSERT')
 THEN RAISE EXCEPTION 'runtime role can forge a sealed receipt'; END IF;
 INSERT INTO ah.workspace VALUES(w,w::text);
 INSERT INTO ah.queue VALUES(w,'DEV',true),(w,'BLIND',true);
 INSERT INTO ah.principal(id) VALUES(manager),(worker),(other_worker),(reader);
 INSERT INTO ah.membership VALUES(w,manager,'MANAGE'),(w,worker,'WORKER'),(w,other_worker,'WORKER'),
                                 (w,reader,'READ');
 INSERT INTO ah.credential VALUES(mgr,w,manager,now()+interval '1 hour'),
                                 (wrk,w,worker,now()+interval '1 hour'),
                                 (other_key,w,other_worker,now()+interval '1 hour'),
                                 (viewer,w,reader,now()+interval '1 hour');
 FOREACH mode IN ARRAY ARRAY['legacy','success','expired','cancel','revoked','changed','reclaim','blind'] LOOP
   v:=gen_random_uuid(); e:=gen_random_uuid(); s:=gen_random_uuid();
   digest:=encode(sha256(convert_to(v::text,'UTF8')),'hex');
   INSERT INTO ah.dataset_version VALUES(w,v,digest,CASE WHEN mode='blind' THEN 'HOLDOUT' ELSE 'SYNTHETIC' END,f,1,100);
   INSERT INTO ah.experiment(workspace_id,id,version_id,plan_sha,approved,symbols,independent_receipt)
     VALUES(w,e,v,repeat('d',64),true,ARRAY['XAUUSD'],mode<>'legacy');
   t:=(ah.request(mgr,'submit',jsonb_build_object('experiment',e,'key','case-'||mode))->>'id')::uuid;
   doc:=jsonb_build_object('input_sha256',digest,'classification','SYNTHETIC','experiment','ALPHA-001',
     'verified',true,'samples',0,'symbols',jsonb_build_array('XAUUSD'),
     'results','{"XAUUSD":{"counts":{"A":0,"B":0,"C":0,"D":0}}}'::jsonb);
   raw:=convert_to(doc::text,'UTF8');
   inventory:='{}';
   FOREACH item IN ARRAY ARRAY['checksums.json','folds.json','features.parquet','labels.parquet','ledger.parquet',
          'groups.parquet','curves.parquet','summary.json','report.md'] LOOP
     inventory:=inventory||jsonb_build_object(item,CASE WHEN item='summary.json'
          THEN encode(sha256(raw),'hex') ELSE repeat('0',64) END);
   END LOOP;
   IF mode='blind' THEN
      IF ah.prepare_sealed_receipt(wrk,t,1,s,inventory)<>'{"error":403}'
      THEN RAISE EXCEPTION 'BLIND accepted'; END IF;
      CONTINUE;
   END IF;
   lease:=ah.request(wrk,'claim','{}');
   IF (lease->>'id')::uuid IS DISTINCT FROM t THEN RAISE EXCEPTION 'unexpected lease: % (%)',lease,mode; END IF;
   lease:=jsonb_build_object('id',t,'epoch',1);
   proof:=(ah.request(wrk,'prepare_complete',lease)-'bundle') ||
          jsonb_build_object('bundle',inventory->>'checksums.json');
   IF ah.request(wrk,'complete',lease||jsonb_build_object('summary',doc)) <> '{"error":400}'::jsonb
   THEN RAISE EXCEPTION 'summary-only completion accepted'; END IF;
   IF mode='legacy' THEN
      IF ah.request(wrk,'complete',lease||jsonb_build_object('summary',doc,'proof',proof))
         <> jsonb_build_object('id',t)
      THEN RAISE EXCEPTION 'managed file verification broke'; END IF;
      CONTINUE;
   END IF;
   IF ah.prepare_sealed_receipt(wrk,t,1,s,inventory-'checksums.json')<>'{"error":400}'
   THEN RAISE EXCEPTION 'incomplete pinned inventory accepted'; END IF;
   IF mode='success' THEN
     BEGIN
       PERFORM ah.prepare_sealed_receipt(wrk,t,1,s,inventory || jsonb_build_object('manifest.json',repeat('f',64)));
       RAISE EXCEPTION 'mismatched pinned worker manifest accepted';
     EXCEPTION WHEN SQLSTATE 'P0409' THEN NULL;
     END;
     IF EXISTS(SELECT 1 FROM ah.sealed_receipt_ticket WHERE workspace_id=w AND task_id=t)
     THEN RAISE EXCEPTION 'mismatched worker manifest left a ticket'; END IF;
     IF ah.prepare_sealed_receipt(wrk,t,1,s,inventory || jsonb_build_object('extra.json',digest)) <> '{"error":400}'::jsonb
     THEN RAISE EXCEPTION 'unrecognized tenth artifact accepted'; END IF;
     inventory:=inventory||jsonb_build_object('manifest.json',digest);
   END IF;
   got:=ah.prepare_sealed_receipt(wrk,t,1,s,inventory);
   ticket:=(got->>'ticket')::uuid;
   IF ticket IS NULL OR ah.prepare_sealed_receipt(wrk,t,1,s,inventory) IS DISTINCT FROM got
   THEN RAISE EXCEPTION 'prepare not idempotent: %',got; END IF;
   IF ah.prepare_sealed_receipt(wrk,t,1,gen_random_uuid(),inventory)<>'{"error":409}'
   THEN RAISE EXCEPTION 'replaced seal accepted'; END IF;
   BEGIN
     PERFORM ah.request(wrk,'complete',lease||jsonb_build_object('summary',doc,'proof',proof));
     RAISE EXCEPTION 'legacy worker completed an opted-in task';
   EXCEPTION WHEN insufficient_privilege THEN NULL;
   END;
   IF mode='success' THEN
     IF ah.finalize_sealed_receipt(other_key,ticket,s,raw)<>'{"error":403}'
        OR ah.finalize_sealed_receipt(wrk,ticket,gen_random_uuid(),raw)<>'{"error":403}'
        OR ah.finalize_sealed_receipt(wrk,ticket,s,raw||convert_to(' ','UTF8'))<>'{"error":400}'
     THEN RAISE EXCEPTION 'worker, seal or exact bytes not fenced'; END IF;
     IF ah.finalize_sealed_receipt(wrk,ticket,s,raw) <> jsonb_build_object('id',t)
        OR ah.finalize_sealed_receipt(wrk,ticket,s,raw) <> jsonb_build_object('id',t)
     THEN RAISE EXCEPTION 'valid finalize or retry failed'; END IF;
     IF (SELECT count(*) FROM ah.artifact WHERE workspace_id=w AND task_id=t)<>1
        OR (SELECT count(*) FROM ah.outbox WHERE workspace_id=w AND task_id=t AND event_type='complete')<>1
     THEN RAISE EXCEPTION 'completion was not stored exactly once'; END IF;
     IF ah.request(viewer,'list','{}')->'tasks' <> '[]'::jsonb
     THEN RAISE EXCEPTION 'unpublished result visible to reader'; END IF;
     proof:=ah.request(mgr,'prepare_publish',jsonb_build_object('id',t));
     UPDATE ah.experiment SET approved=false WHERE workspace_id=w AND id=e;
     IF ah.request(mgr,'publish',jsonb_build_object('id',t,'proof',proof)) <> '{"error":403}'::jsonb
     THEN RAISE EXCEPTION 'withdrawn approval allowed publication'; END IF;
     UPDATE ah.experiment SET approved=true,plan_sha=repeat('e',64) WHERE workspace_id=w AND id=e;
     BEGIN
       proof:=ah.request(mgr,'prepare_publish',jsonb_build_object('id',t));
       PERFORM ah.request(mgr,'publish',jsonb_build_object('id',t,'proof',proof));
       RAISE EXCEPTION 'changed registration allowed publication';
     EXCEPTION WHEN SQLSTATE 'P0409' THEN NULL;
     END;
     UPDATE ah.experiment SET plan_sha=repeat('d',64) WHERE workspace_id=w AND id=e;
     proof:=ah.request(mgr,'prepare_publish',jsonb_build_object('id',t));
     FOR retry IN 1..2 LOOP
       IF ah.request(mgr,'publish',jsonb_build_object('id',t,'proof',proof)) <> jsonb_build_object('id',t)
       THEN RAISE EXCEPTION 'verified publication or retry failed'; END IF;
     END LOOP;
     IF (SELECT count(*) FROM ah.publication WHERE workspace_id=w AND task_id=t)<>1
        OR (SELECT count(*) FROM ah.outbox WHERE workspace_id=w AND task_id=t AND event_type='publish')<>1
        OR ah.request(viewer,'list','{}')#>>'{tasks,0,summary,samples}' IS DISTINCT FROM '0'
     THEN RAISE EXCEPTION 'verified publication was not stored or visible exactly once'; END IF;
     CONTINUE;
   END IF;
   IF mode='expired' THEN UPDATE ah.sealed_receipt_ticket SET expires_at=clock_timestamp() WHERE id=ticket;
   ELSIF mode='cancel' THEN PERFORM ah.request(mgr,'cancel',jsonb_build_object('id',t));
   ELSIF mode='revoked' THEN UPDATE ah.credential SET revoked=true WHERE fingerprint=wrk;
   ELSIF mode='changed' THEN UPDATE ah.experiment SET plan_sha=repeat('e',64) WHERE workspace_id=w AND id=e;
   ELSIF mode='reclaim' THEN
     UPDATE ah.task SET lease_until=clock_timestamp() WHERE workspace_id=w AND id=t;
     PERFORM ah.request(other_key,'claim','{}');
     UPDATE ah.task SET available_at=clock_timestamp() WHERE workspace_id=w AND id=t;
     IF ah.request(other_key,'claim','{}')->>'epoch' IS DISTINCT FROM '2'
     THEN RAISE EXCEPTION 'test did not reclaim lease'; END IF;
   END IF;
   IF ah.finalize_sealed_receipt(wrk,ticket,s,raw) IS DISTINCT FROM
      (CASE WHEN mode='revoked' THEN '{"error":403}'::jsonb ELSE '{"error":409}'::jsonb END)
   THEN RAISE EXCEPTION 'unexpected finalization for %',mode; END IF;
   IF EXISTS(SELECT 1 FROM ah.artifact WHERE workspace_id=w AND task_id=t)
   THEN RAISE EXCEPTION 'fenced task got an artifact: %',mode; END IF;
   IF ah.request(mgr,'publish',jsonb_build_object('id',t)) <> '{"error":409}'::jsonb
      OR EXISTS(SELECT 1 FROM ah.publication WHERE workspace_id=w AND task_id=t)
   THEN RAISE EXCEPTION 'fenced task was published: %',mode; END IF;
   UPDATE ah.credential SET revoked=false WHERE fingerprint=wrk;
   UPDATE ah.task SET state='FAILED',lease_until=null WHERE workspace_id=w AND id=t;
 END LOOP;
END $test$;
ROLLBACK;
