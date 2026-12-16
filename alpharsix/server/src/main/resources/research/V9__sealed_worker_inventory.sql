-- The old nine-file tickets remain readable. The independent worker handoff also seals manifest.json.
CREATE OR REPLACE FUNCTION ah.valid_sealed_inventory(doc jsonb) RETURNS boolean
LANGUAGE sql IMMUTABLE STRICT SET search_path=pg_catalog AS $$
 SELECT CASE WHEN jsonb_typeof(doc) <> 'object' THEN false ELSE
   doc ?& ARRAY['checksums.json','folds.json','features.parquet','labels.parquet','ledger.parquet',
                'groups.parquet','curves.parquet','summary.json','report.md']
   AND (SELECT (count(*)=9 OR (count(*)=10 AND doc ? 'manifest.json'))
               AND bool_and(jsonb_typeof(value)='string'
                     AND (value #>> '{}') COLLATE "C" ~ '^[0-9a-f]{64}$') FROM jsonb_each(doc))
 END
$$;

-- If manifest.json is present, it must be the exact registered input; enforce in SQL as well as Java.
CREATE FUNCTION ah.check_sealed_worker_manifest() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,ah AS $$
BEGIN
 IF NEW.inventory ? 'manifest.json'
      AND (NEW.inventory->>'manifest.json') IS DISTINCT FROM NEW.manifest_sha
 THEN RAISE EXCEPTION 'sealed worker manifest differs from registered input' USING ERRCODE='P0409'; END IF;
 RETURN NEW;
END
$$;
CREATE TRIGGER check_sealed_worker_manifest BEFORE INSERT OR UPDATE OF inventory,manifest_sha
 ON ah.sealed_receipt_ticket FOR EACH ROW EXECUTE FUNCTION ah.check_sealed_worker_manifest();
