-- Return the exact approved TRAIN identity to the trusted HTTP service, not to the browser.
CREATE FUNCTION ah.factor_train_guard(fingerprint_in text, op text, body jsonb)
RETURNS jsonb LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,ah AS $$
DECLARE
 w uuid; eid uuid; identity_doc jsonb;
BEGIN
 SELECT c.workspace_id INTO w FROM credential c JOIN membership m USING(workspace_id,principal_id)
 JOIN principal p ON p.id=c.principal_id
 WHERE c.fingerprint=fingerprint_in AND NOT c.revoked AND c.expires_at>clock_timestamp()
   AND p.enabled AND m.capability='MANAGE' FOR SHARE OF c,m,p;
 IF NOT FOUND THEN RETURN '{"error":403}'; END IF;
 IF op IS NULL OR op NOT IN ('lookup','submit') OR body->>'experiment' IS NULL THEN RETURN '{"error":400}'; END IF;
 eid:=(body->>'experiment')::uuid;
 SELECT jsonb_build_object('input',d.manifest_sha,'plan',e.plan_sha,'symbols',ah.sorted_symbols(e.symbols))
 INTO identity_doc FROM experiment e JOIN dataset_version d ON (d.workspace_id,d.id)=(e.workspace_id,e.version_id)
 WHERE e.workspace_id=w AND e.id=eid AND e.approved AND d.classification='TRAIN' FOR SHARE OF e,d;
 IF NOT FOUND THEN RETURN '{"error":403}'; END IF;
 IF op='lookup' THEN RETURN identity_doc; END IF;
 IF body->'checked' IS DISTINCT FROM identity_doc THEN RETURN '{"error":409}'; END IF;
 RETURN ah.factor_train_request(fingerprint_in,'submit',body - 'checked');
EXCEPTION WHEN invalid_text_representation THEN RETURN '{"error":400}';
END
$$;
REVOKE ALL ON FUNCTION ah.factor_train_guard(text,text,jsonb) FROM PUBLIC;
