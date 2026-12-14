-- Local dashboard projection only. This inbox is not a delivery acknowledgement for external channels.
CREATE TABLE ah.inbox (
 consumer text NOT NULL, event_id bigint REFERENCES ah.outbox,
 received_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY(consumer,event_id));
CREATE TABLE ah.task_activity (
 workspace_id uuid, task_id uuid, last_event bigint NOT NULL REFERENCES ah.outbox,
 event_type text NOT NULL, occurred_at timestamptz NOT NULL,
 PRIMARY KEY(workspace_id,task_id), FOREIGN KEY(workspace_id,task_id) REFERENCES ah.task);
CREATE FUNCTION ah.project_events() RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,ah AS $$
DECLARE rec record; n int:=0;
BEGIN
 FOR rec IN SELECT * FROM outbox WHERE delivered_at IS NULL ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED LOOP
   INSERT INTO inbox(consumer,event_id) VALUES('research-dashboard',rec.id) ON CONFLICT DO NOTHING;
   IF FOUND THEN
     INSERT INTO task_activity VALUES(rec.workspace_id,rec.task_id,rec.id,rec.event_type,rec.occurred_at)
     ON CONFLICT(workspace_id,task_id) DO UPDATE SET last_event=excluded.last_event,
       event_type=excluded.event_type,occurred_at=excluded.occurred_at
     WHERE task_activity.last_event<excluded.last_event;
   END IF;
   UPDATE outbox SET delivered_at=clock_timestamp() WHERE id=rec.id;
   n:=n+1;
 END LOOP;
 RETURN n;
END $$;
REVOKE ALL ON FUNCTION ah.project_events() FROM PUBLIC;
