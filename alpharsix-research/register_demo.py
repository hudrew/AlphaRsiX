"""Pipe the SQL into an EMPTY, isolated test database. Synthetic partitions only."""
import hashlib
import json
import os
import re
from pathlib import Path
import sys
import uuid



def main(manifest_path: str) -> None:
    raw = Path(manifest_path).read_bytes()
    manifest = json.loads(raw)
    if manifest['classification']!='SYNTHETIC':
        raise ValueError('demo requires synthetic data')
    keys = {role:os.environ[name] for role,name in [('MANAGE','ADMIN_API_TOKEN'),('READ','VIEWER_API_TOKEN'),('WORKER','ALPHA_WORKER_KEY')]}
    if min(map(len,keys.values())) < 32 or len(set(keys.values()))!=3:
        raise ValueError('provide three distinct ephemeral credentials')
    w, v, e = [uuid.uuid4() for _ in range(3)]
    plan_key = manifest.get('plan_file', 'alpha-001.yaml')
    plan = bytes.fromhex(manifest['config'][plan_key]).hex()
    symbols = manifest['plan']['symbols']
    if (not isinstance(symbols, list) or not 1 <= len(symbols) <= 128
        or any(not isinstance(s, str) or not re.fullmatch(r'[A-Z0-9._-]{2,24}', s) for s in symbols)
        or len(set(symbols)) != len(symbols)):
        raise ValueError('invalid registered universe')
    symbol_sql = ','.join(f"'{s}'" for s in sorted(symbols))
    start = min(int(manifest['sources'][s]['firstTickUtcMs']) for s in symbols)
    end = max(int(manifest['sources'][s]['lastTickUtcMs']) for s in symbols)+1
    print(f"""BEGIN;
    LOCK TABLE ah.workspace IN EXCLUSIVE MODE;
    DO $$ BEGIN IF EXISTS(SELECT 1 FROM ah.workspace) THEN RAISE EXCEPTION 'expected empty demo'; END IF; END $$;
    INSERT INTO ah.workspace VALUES('{w}','alpha-synthetic');
    INSERT INTO ah.queue VALUES('{w}','DEV',true);
    INSERT INTO ah.dataset_version VALUES('{w}','{v}','{hashlib.sha256(raw).hexdigest()}','SYNTHETIC',gen_random_uuid(),{start},{end});
    INSERT INTO ah.experiment(workspace_id,id,version_id,plan_sha,approved,symbols)
    VALUES('{w}','{e}','{v}','{plan}',true,ARRAY[{symbol_sql}]);""")
    for role,key in keys.items():
        actor = uuid.uuid4()
        print(f"""INSERT INTO ah.principal(id) VALUES('{actor}');
    INSERT INTO ah.membership VALUES('{w}','{actor}','{role}');
    INSERT INTO ah.credential VALUES('{hashlib.sha256(key.encode()).hexdigest()}','{w}','{actor}',clock_timestamp()+interval '1 hour');""")
    print('COMMIT;')


if __name__ == "__main__":
    main(sys.argv[1])
