-- Opt-in only. The HTTP database role must not own these objects or execute the verifier functions.
ALTER TABLE ah.experiment ADD COLUMN independent_receipt boolean NOT NULL DEFAULT false;

CREATE FUNCTION ah.valid_sealed_inventory(doc jsonb) RETURNS boolean
LANGUAGE sql IMMUTABLE STRICT SET search_path=pg_catalog AS $$
 SELECT CASE WHEN jsonb_typeof(doc) <> 'object' THEN false ELSE
   doc ?& ARRAY['checksums.json','folds.json','features.parquet','labels.parquet','ledger.parquet',
                'groups.parquet','curves.parquet','summary.json','report.md']
   AND (SELECT count(*)=9 AND bool_and(jsonb_typeof(value)='string'
                     AND (value #>> '{}') COLLATE "C" ~ '^[0-9a-f]{64}$') FROM jsonb_each(doc))
 END
$$;

CREATE TABLE ah.sealed_receipt_ticket (
 id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
 workspace_id uuid NOT NULL, task_id uuid NOT NULL, lease_epoch integer NOT NULL,
 worker_id uuid NOT NULL, experiment_id uuid NOT NULL, version_id uuid NOT NULL,
 plan_sha text NOT NULL, manifest_sha text NOT NULL, symbols text[] NOT NULL, classification text NOT NULL,
 seal_id uuid NOT NULL, inventory jsonb NOT NULL CHECK (ah.valid_sealed_inventory(inventory) IS TRUE),
 expires_at timestamptz NOT NULL, completed_at timestamptz,
 FOREIGN KEY (workspace_id,task_id,lease_epoch) REFERENCES ah.task_attempt,
 UNIQUE (workspace_id,task_id,lease_epoch), UNIQUE (seal_id)
);
REVOKE ALL ON TABLE ah.sealed_receipt_ticket FROM PUBLIC;

-- Only a trusted service may provide a seal identifier and its independently pinned digest inventory.
-- The worker fingerprint authorizes the current lease, not access to these functions.
CREATE FUNCTION ah.prepare_sealed_receipt(fingerprint_in text, task_in uuid, epoch_in integer,
                                          seal_in uuid, inventory_in jsonb)
RETURNS jsonb LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,ah AS $$
DECLARE w uuid; actor_id uuid; t ah.task; e ah.experiment; d ah.dataset_version; ticket ah.sealed_receipt_ticket;
BEGIN
 IF seal_in IS NULL OR ah.valid_sealed_inventory(inventory_in) IS DISTINCT FROM true
 THEN RETURN '{"error":400}'; END IF;
 SELECT c.workspace_id,c.principal_id INTO w,actor_id FROM credential c
 JOIN membership m USING(workspace_id,principal_id) JOIN principal p ON p.id=c.principal_id
 WHERE c.fingerprint=fingerprint_in AND NOT c.revoked AND c.expires_at>clock_timestamp()
   AND m.capability='WORKER' AND p.enabled FOR SHARE OF c,m,p;
 IF NOT FOUND THEN RETURN '{"error":403}'; END IF;
 SELECT * INTO t FROM task WHERE workspace_id=w AND id=task_in FOR UPDATE;
 IF NOT FOUND OR t.queue_code<>'DEV' OR t.worker_id IS DISTINCT FROM actor_id
 THEN RETURN '{"error":403}'; END IF;
 IF t.state<>'RUNNING' OR t.lease_epoch IS DISTINCT FROM epoch_in OR t.lease_until<=clock_timestamp()
 THEN RETURN '{"error":409}'; END IF;
 SELECT * INTO e FROM experiment WHERE workspace_id=w AND id=t.experiment_id FOR SHARE;
 SELECT * INTO d FROM dataset_version WHERE workspace_id=w AND id=e.version_id FOR SHARE;
 IF NOT e.approved OR NOT e.independent_receipt OR d.classification NOT IN ('SYNTHETIC','TRAIN')
 THEN RETURN '{"error":403}'; END IF;
 IF t.lease_until<=clock_timestamp() THEN RETURN '{"error":409}'; END IF;

 SELECT * INTO ticket FROM sealed_receipt_ticket WHERE workspace_id=w AND task_id=task_in AND lease_epoch=epoch_in;
 IF FOUND THEN
   IF ticket.seal_id<>seal_in OR ticket.inventory<>inventory_in OR ticket.expires_at<=clock_timestamp()
   THEN RETURN '{"error":409}'; END IF;
 ELSE
   INSERT INTO sealed_receipt_ticket(workspace_id,task_id,lease_epoch,worker_id,experiment_id,version_id,
       plan_sha,manifest_sha,symbols,classification,seal_id,inventory,expires_at)
   VALUES(w,task_in,epoch_in,actor_id,e.id,d.id,e.plan_sha,d.manifest_sha,
       ah.sorted_symbols(e.symbols),d.classification,seal_in,inventory_in,
       least(t.lease_until,clock_timestamp()+interval '45 seconds'))
   ON CONFLICT DO NOTHING RETURNING * INTO ticket;
   IF NOT FOUND THEN RETURN '{"error":409}'; END IF;
 END IF;
 RETURN jsonb_build_object('ticket',ticket.id,'workspace',w,'expires_at',ticket.expires_at,
    'plan',ticket.plan_sha,'input',ticket.manifest_sha,'symbols',ticket.symbols);
END $$;

-- Protect the existing completion path as well as any later INSERT into artifact.
CREATE FUNCTION ah.require_sealed_receipt() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,ah AS $$
BEGIN
 IF EXISTS (SELECT 1 FROM task t JOIN experiment e ON e.workspace_id=t.workspace_id AND e.id=t.experiment_id
     WHERE t.workspace_id=NEW.workspace_id AND t.id=NEW.task_id AND e.independent_receipt
     FOR SHARE OF e)
 AND NOT EXISTS (SELECT 1 FROM sealed_receipt_ticket r WHERE r.workspace_id=NEW.workspace_id
     AND r.task_id=NEW.task_id AND r.lease_epoch=NEW.lease_epoch AND completed_at IS NOT NULL)
 THEN RAISE EXCEPTION 'independent research receipt required' USING ERRCODE='42501'; END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER require_sealed_receipt BEFORE INSERT ON ah.artifact
 FOR EACH ROW EXECUTE FUNCTION ah.require_sealed_receipt();

-- Invoke only after independently checking every file byte against the pinned inventory.
-- No filesystem access occurs in either transaction; this transaction atomically consumes the receipt.
CREATE FUNCTION ah.finalize_sealed_receipt(fingerprint_in text, ticket_in uuid,
                                           verified_seal uuid, summary_bytes bytea)
RETURNS jsonb LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,ah AS $$
DECLARE w uuid; actor_id uuid; t ah.task; e ah.experiment; d ah.dataset_version;
  ticket ah.sealed_receipt_ticket; doc jsonb; reply jsonb; digest text;
BEGIN
 IF summary_bytes IS NULL OR octet_length(summary_bytes) NOT BETWEEN 1 AND 65536
 THEN RETURN '{"error":400}'; END IF;
 SELECT c.workspace_id,c.principal_id INTO w,actor_id FROM credential c
 JOIN membership m USING(workspace_id,principal_id) JOIN principal p ON p.id=c.principal_id
 WHERE c.fingerprint=fingerprint_in AND NOT c.revoked AND c.expires_at>clock_timestamp()
   AND m.capability='WORKER' AND p.enabled FOR SHARE OF c,m,p;
 IF NOT FOUND THEN RETURN '{"error":403}'; END IF;
 SELECT * INTO ticket FROM sealed_receipt_ticket WHERE workspace_id=w AND id=ticket_in AND worker_id=actor_id;
 IF NOT FOUND OR ticket.seal_id IS DISTINCT FROM verified_seal THEN RETURN '{"error":403}'; END IF;
 digest:=encode(sha256(summary_bytes),'hex');
 IF digest IS DISTINCT FROM ticket.inventory->>'summary.json' THEN RETURN '{"error":400}'; END IF;
 SELECT * INTO t FROM task WHERE workspace_id=w AND id=ticket.task_id FOR UPDATE;
 SELECT * INTO ticket FROM sealed_receipt_ticket WHERE workspace_id=w AND id=ticket_in;
 IF t.queue_code<>'DEV' OR t.worker_id IS DISTINCT FROM actor_id OR t.lease_epoch<>ticket.lease_epoch
 THEN RETURN '{"error":409}'; END IF;
 SELECT * INTO e FROM experiment WHERE workspace_id=w AND id=t.experiment_id FOR SHARE;
 SELECT * INTO d FROM dataset_version WHERE workspace_id=w AND id=e.version_id FOR SHARE;
 IF NOT e.approved OR NOT e.independent_receipt OR d.classification NOT IN ('SYNTHETIC','TRAIN')
 THEN RETURN '{"error":403}'; END IF;
 IF ROW(e.id,d.id,e.plan_sha,d.manifest_sha,ah.sorted_symbols(e.symbols),d.classification)
    IS DISTINCT FROM ROW(ticket.experiment_id,ticket.version_id,ticket.plan_sha,ticket.manifest_sha,
                         ticket.symbols,ticket.classification)
 THEN RETURN '{"error":409}'; END IF;
 IF t.state='SUCCEEDED' AND ticket.completed_at IS NOT NULL THEN RETURN jsonb_build_object('id',t.id); END IF;
 IF t.state<>'RUNNING' OR t.lease_until<=clock_timestamp() OR ticket.expires_at<=clock_timestamp()
 THEN RETURN '{"error":409}'; END IF;
 BEGIN
   doc:=convert_from(summary_bytes,'UTF8')::jsonb;
 EXCEPTION WHEN character_not_in_repertoire OR invalid_text_representation OR untranslatable_character THEN
   RETURN '{"error":400}';
 END;

 UPDATE sealed_receipt_ticket SET completed_at=clock_timestamp() WHERE id=ticket_in;
 reply:=ah.request(fingerprint_in,'complete',jsonb_build_object(
   'id',t.id,'epoch',t.lease_epoch,'summary',doc,'proof',jsonb_build_object(
     'workspace',w,'epoch',t.lease_epoch,'input',ticket.manifest_sha,'plan',ticket.plan_sha,
     'classification',ticket.classification,'bundle',ticket.inventory->>'checksums.json')));
 IF reply ? 'error' THEN UPDATE sealed_receipt_ticket SET completed_at=NULL WHERE id=ticket_in; END IF;
 RETURN reply;
END $$;

REVOKE ALL ON FUNCTION ah.prepare_sealed_receipt(text,uuid,integer,uuid,jsonb) FROM PUBLIC;
REVOKE ALL ON FUNCTION ah.finalize_sealed_receipt(text,uuid,uuid,bytea) FROM PUBLIC;
