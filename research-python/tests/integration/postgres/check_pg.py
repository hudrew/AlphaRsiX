"""Run against a fresh disposable PostgreSQL container with the migrations installed."""
import hashlib
import json
import subprocess
import sys
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path


def uid():
    return str(uuid.uuid4())


class Scenario:
    def __init__(self, container, manifest_sha, seal):
        assert container.startswith('alpha-pg-')
        self.container = container
        self.manifest_sha = manifest_sha
        self.seal = seal
        self.family = uid()

    def sql(self, statement):
        return subprocess.run(['docker', 'exec', '-i', self.container, 'psql', '-qAtX', '-U', 'postgres',
                               '-v', 'ON_ERROR_STOP=1'], input=statement, text=True, check=True,
                              stdout=subprocess.PIPE).stdout.strip()

    def request(self, actor, op, **data):
        body = json.dumps(data).replace("'", "''")
        return json.loads(self.sql(f"SET ROLE alpha_test; SELECT ah.request('{actor}', '{op}', '{body}');"))

    def setup(self):
        w = uid()
        self.sql(f"insert into ah.workspace values('{w}','{w}'); "
                 f"insert into ah.queue values('{w}','DEV',true),('{w}','BLIND',true)")
        keys = []
        for role in ['MANAGE', 'READ', 'WORKER', 'WORKER', 'VALIDATOR']:
            actor, token = uid(), uuid.uuid4().hex + uuid.uuid4().hex
            self.sql(f"""insert into ah.principal(id) values('{actor}');
            insert into ah.membership values('{w}','{actor}','{role}');
            insert into ah.credential values('{token}','{w}','{actor}',now()+interval '1 hour');""")
            keys.append(token)
        return w, keys

    def register(self, w, split, start=1):
        e, v = uid(), uid()
        sha = self.manifest_sha if split == 'SYNTHETIC' else uuid.uuid4().hex * 2
        self.sql(f"""insert into ah.dataset_version values('{w}','{v}','{sha}','{split}','{self.family}',
        {start},100); insert into ah.experiment values('{w}','{e}','{v}','{'a'*64}',true)""")
        return e

    def proof(self, actor, op, **ref):
        result = self.request(actor, 'prepare_' + op, **ref)
        assert 'error' not in result, result
        assert not result['bundle'] or result['bundle'] == self.seal
        return dict(result, bundle=self.seal)


def verify_submission(db, w, actors, other_workspace):
    admin, viewer, worker, other, _ = actors
    admin2 = other_workspace[1][0]
    e = db.register(w, 'SYNTHETIC')
    body = dict(experiment=e, key='test-key')
    assert db.request(viewer, 'submit', **body) == db.request(admin2, 'submit', **body) == {'error': 403}
    with ThreadPoolExecutor(10) as pool:
        ids = set(pool.map(lambda _: db.request(admin, 'submit', **body)['id'], range(100)))
    assert len(ids) == 1
    tid = ids.pop()
    assert db.request(admin, 'submit', experiment=uid(), key='test-key') == {'error': 409}
    assert db.request(admin2, 'cancel', id=tid) == {'error': 403}
    with ThreadPoolExecutor(2) as pool:
        leases = list(pool.map(lambda a: db.request(a, 'claim', queue='DEV'), [worker, other]))
    assert leases.count({}) == 1
    owner = next(a for a, lease in zip([worker, other], leases) if lease)
    return e, tid, owner


def verify_completion(db, tid, owner, report):
    lease = dict(id=tid, epoch=1)
    assert db.request(owner, 'renew', **lease) == {'id': tid}
    proof = db.proof(owner, 'complete', **lease)
    assert db.request(owner, 'complete', **lease, summary=report) == {'error': 400}
    assert db.request(owner, 'complete', **lease, summary={}, proof=proof) == {'error': 400}
    db.sql(f"update ah.task set lease_until=now() where id='{tid}'")
    assert db.request(owner, 'complete', **lease, summary=report, proof=proof) == {'error': 409}
    assert db.request(owner, 'claim', queue='DEV') == {}
    db.sql(f"update ah.task set available_at=now() where id='{tid}'")
    assert db.request(owner, 'claim', queue='DEV')['epoch'] == 2
    assert db.request(owner, 'complete', **lease, summary=report, proof=proof) == {'error': 409}
    lease = dict(id=tid, epoch=2)
    proof = db.proof(owner, 'complete', **lease)
    db.sql(f"update ah.credential set revoked=true where fingerprint='{owner}'")
    assert db.request(owner, 'complete', **lease, summary=report, proof=proof) == {'error': 403}
    db.sql(f"update ah.credential set revoked=false where fingerprint='{owner}'")
    assert db.request(owner, 'complete', **lease, proof=proof, summary=dict(
        report, symbols=['XAUUSD'], results={'XAUUSD': report['results']['XAUUSD']})) == {'error': 400}
    for _ in range(2):
        assert db.request(owner, 'complete', **lease, summary=report, proof=proof) == {'id': tid}
    assert db.request(owner, 'complete', **lease, summary=report,
                      proof=dict(proof, bundle='f'*64)) == {'error': 409}


def verify_gold_registration(db, w, actors, report):
    admin, _, worker = actors[:3]
    e, v = uid(), uid()
    gold = dict(report, symbols=['XAUUSD'], input_sha256=uuid.uuid4().hex * 2,
                results={'XAUUSD': report['results']['XAUUSD']})
    db.sql(f"""insert into ah.dataset_version values('{w}','{v}','{gold["input_sha256"]}',
           'SYNTHETIC','{db.family}',1,100);
           insert into ah.experiment(workspace_id,id,version_id,plan_sha,approved,symbols)
           values('{w}','{e}','{v}','{'c'*64}',true,ARRAY['XAUUSD']);""")
    task = db.request(admin, 'submit', experiment=e, key='gold-test')['id']
    lease = db.request(worker, 'claim', queue='DEV')
    assert (lease['id'], lease['epoch'], lease['symbols'], lease['input'], lease['plan']) == (
        task, 1, ['XAUUSD'], gold['input_sha256'], 'c' * 64)
    ref = dict(id=task, epoch=1)
    proof = db.proof(worker, 'complete', **ref)
    for bad in (
        dict(gold, results={}),
        dict(gold, results=report['results']),
        dict(gold, symbols=['USDJPY']),
        dict(gold, symbols='XAUUSD'),
        dict(gold, symbols=['XAUUSD', 'XAUUSD']),
        dict(gold, results={'USDJPY': gold['results']['XAUUSD']}),
        dict(gold, input_sha256='0' * 64),
        dict(gold, samples=-1),
        dict(gold, samples=1.5),
        dict(gold, results={'XAUUSD': dict(gold['results']['XAUUSD'], coverage='NaN')}),
        dict(gold, results={'XAUUSD': dict(gold['results']['XAUUSD'], counts={'A': 0, 'B': 0, 'C': 0})}),
    ):
        assert db.request(worker, 'complete', **ref, proof=proof, summary=bad) == {'error': 400}
        assert db.sql(f"select state from ah.task where id='{task}'") == 'RUNNING'
    for _ in range(2):
        assert db.request(worker, 'complete', **ref, proof=proof, summary=gold) == {'id': task}
    assert db.request(worker, 'complete', **ref, proof=proof, summary=dict(
        gold, samples=gold['samples'] + 1)) == {'error': 409}
    assert db.sql(f"""select sha256=encode(sha256(convert_to(summary::text,'UTF8')),'hex')
                   from ah.artifact where task_id='{task}'""") == 't'
    summaries = {row['id']: row['summary'] for row in db.request(admin, 'list')['tasks']}
    assert list(summaries[task]['results']) == ['XAUUSD']
    print('PASS: registered XAUUSD universe, typed receipt, canonical digest, replay fencing')


def verify_publication(db, tid, experiment, actors, other_actors, report):
    admin, viewer = actors[:2]
    viewer2 = other_actors[1]
    assert db.request(viewer, 'list')['tasks'] == []
    assert db.request(admin, 'publish', id=tid) == {'error': 400}
    proof = db.proof(admin, 'publish', id=tid)
    assert db.request(admin, 'publish', id=tid, proof=dict(proof, bundle='f'*64)) == {'error': 409}
    db.sql(f"update ah.credential set revoked=true where fingerprint='{admin}'")
    assert db.request(admin, 'publish', id=tid, proof=proof) == {'error': 403}
    db.sql(f"update ah.credential set revoked=false where fingerprint='{admin}'")
    db.sql(f"update ah.experiment set approved=false where id='{experiment}'")
    assert db.request(admin, 'publish', id=tid, proof=proof) == {'error': 403}
    assert db.sql('select count(*) from ah.publication') == '0'
    db.sql(f"update ah.experiment set approved=true where id='{experiment}'")
    for _ in range(2):
        assert db.request(admin, 'publish', id=tid, proof=proof) == {'id': tid}
    assert db.request(viewer, 'list')['tasks'][0]['summary']['samples'] == report['samples']
    assert db.request(viewer2, 'list')['tasks'] == []
    assert db.sql('select count(*) from ah.artifact') == db.sql('select count(*) from ah.publication') == '1'
    db.sql(f"update ah.credential set revoked=true where fingerprint='{viewer}'")
    assert db.request(viewer, 'list') == {'error': 403}


def verify_holdout(db, workspace, other_workspace):
    for index, (w, actors) in enumerate([workspace, other_workspace], start=1):
        db.request(actors[0], 'submit', experiment=db.register(w, 'HOLDOUT', index), key='holdout-test')
    _, _, worker, _, validator = workspace[1]
    assert db.request(validator, 'claim', queue='DEV') == {'error': 403}
    assert db.request(worker, 'claim', queue='BLIND') == {'error': 403}
    assert db.request(worker, 'claim', queue='DEV') == {}
    assert db.sql('select count(*) from ah.holdout_use') == '0'
    with ThreadPoolExecutor(2) as pool:
        reveals = list(pool.map(lambda a: db.request(a, 'claim', queue='BLIND'), [validator, other_workspace[1][4]]))
    assert reveals.count({'error': 409}) == 1 and db.sql('select count(*) from ah.holdout_use') == '1'


def verify_cancellation(db, w, actors, report):
    admin, _, worker = actors[:3]
    cancelled = db.request(admin, 'submit', experiment=db.register(w, 'TRAIN'), key='cancel-key')['id']
    assert db.request(worker, 'claim', queue='DEV')['id'] == cancelled
    lease = dict(id=cancelled, epoch=1)
    proof = db.proof(worker, 'complete', **lease)
    assert db.request(admin, 'cancel', id=cancelled)['id'] == cancelled
    assert db.request(worker, 'complete', **lease, summary=report, proof=proof) == {'error': 409}
    assert db.request(admin, 'publish', id=cancelled, proof=proof) == {'error': 409}
    db.sql(f"update ah.task set lease_until=now() where id='{cancelled}'")
    assert db.request(worker, 'claim', queue='DEV') == {}
    assert db.sql(f"select state from ah.task where id='{cancelled}'") == 'CANCELLED'
    assert db.request(admin, 'publish', id=cancelled, proof=proof) == {'error': 409}


def main(container, report_path):
    path = Path(report_path)
    report = json.loads(path.read_text(encoding='utf-8'))
    assert report['classification'] == 'SYNTHETIC'
    seal = hashlib.sha256(path.with_name('checksums.json').read_bytes()).hexdigest()
    db = Scenario(container, report['input_sha256'], seal)
    assert db.sql("select count(*) from ah.workspace") == '0'
    db.sql('create role alpha_test; grant usage on schema ah to alpha_test; '
           'grant execute on function ah.request(text,text,jsonb) to alpha_test;')
    workspace, other_workspace = db.setup(), db.setup()
    w, actors = workspace
    e, tid, owner = verify_submission(db, w, actors, other_workspace)
    verify_completion(db, tid, owner, report)
    verify_publication(db, tid, e, actors, other_workspace[1], report)
    verify_holdout(db, workspace, other_workspace)
    print('PASS: competing leases, expiry, stale and revoked writes, sealed completion, review and holdout isolation')
    assert int(db.sql('select ah.project_events()')) > 0
    assert db.sql('select ah.project_events()') == '0'
    assert db.sql('select count(*) from ah.inbox') == db.sql('select count(*) from ah.outbox')
    assert db.sql('select count(*) from ah.task_activity') == db.sql('select count(*) from ah.task')
    verify_cancellation(db, w, actors, report)
    verify_gold_registration(db, w, actors, report)
    print('PASS: projected once, cancellation fences completion and publication, expired cancellation reclaimed')


if __name__ == '__main__':
    main(*sys.argv[1:])
