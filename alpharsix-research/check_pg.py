"""Run against a fresh disposable PostgreSQL container with the migrations installed."""
import json
import subprocess
import sys
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

container, report_path = sys.argv[1:]
assert container.startswith('alpha-pg-')
report = json.loads(Path(report_path).read_text())
assert report['classification']=='SYNTHETIC'


def sql(statement):
    return subprocess.run(['docker','exec','-i',container,'psql','-qAtX','-U','postgres',
                           '-v','ON_ERROR_STOP=1'],input=statement,text=True,check=True,
                          stdout=subprocess.PIPE).stdout.strip()


def request(actor, op, **data):
    body = json.dumps(data).replace("'", "''")
    return json.loads(sql(f"SET ROLE alpha_test; SELECT ah.request('{actor}', '{op}', '{body}');"))


def uid():
    return str(uuid.uuid4())


assert sql("select count(*) from ah.workspace")=='0'
sql('create role alpha_test; grant usage on schema ah to alpha_test; grant execute on function ah.request(text,text,jsonb) to alpha_test;')
family = uid()


def setup():
    w = uid()
    sql(f"insert into ah.workspace values('{w}','{w}'); insert into ah.queue values('{w}','DEV',true),('{w}','BLIND',true)")
    keys = []
    for role in ['MANAGE','READ','WORKER','WORKER','VALIDATOR']:
        actor, token = uid(), uuid.uuid4().hex+uuid.uuid4().hex
        sql(f"""insert into ah.principal(id) values('{actor}');
        insert into ah.membership values('{w}','{actor}','{role}');
        insert into ah.credential values('{token}','{w}','{actor}',now()+interval '1 hour');""")
        keys.append(token)
    return w, keys


def register(w, split, start=1):
    e, v = uid(), uid()
    sql(f"""insert into ah.dataset_version values('{w}','{v}','{report["input_sha256"] if split=="SYNTHETIC" else uuid.uuid4().hex*2}',
    '{split}','{family}',{start},100); insert into ah.experiment values('{w}','{e}','{v}','{'a'*64}',true)""")
    return e


w, (admin, viewer, worker, other, validator) = setup()
w2, (admin2, viewer2, worker2, other2, validator2) = setup()
e = register(w,'SYNTHETIC')
body = dict(experiment=e,key='test-key')
assert request(viewer,'submit',**body)==request(admin2,'submit',**body)=={'error':403}
with ThreadPoolExecutor(10) as pool:
    ids = set(pool.map(lambda _:request(admin,'submit',**body)['id'],range(100)))
assert len(ids)==1
tid = ids.pop()
assert request(admin,'submit',experiment=uid(),key='test-key')=={'error':409}
assert request(admin2,'cancel',id=tid)=={'error':403}
with ThreadPoolExecutor(2) as pool:
    leases = list(pool.map(lambda a:request(a,'claim'),[worker, other]))
assert leases.count({})==1
owner = [worker,other][leases.index({})-1]
lease = dict(id=tid,epoch=1)
assert request(owner,'renew',**lease)=={'id':tid}
assert request(owner,'complete',**lease,summary={})=={'error':400}
sql(f"update ah.task set lease_until=now() where id='{tid}'")
assert request(owner,'complete',**lease,summary=report)=={'error':409}
assert request(worker,'claim')=={}
sql(f"update ah.task set available_at=now() where id='{tid}'")
assert request(worker,'claim')['epoch']==2
assert 'error' in request(owner,'renew',**lease)
assert request(worker,'complete',id=tid,epoch=2,
               summary=dict(report, symbols=['XAUUSD'], results={'XAUUSD': report['results']['XAUUSD']})) == {'error':400}
for _ in range(2):
    assert request(worker,'complete',id=tid,epoch=2,summary=report)=={'id':tid}
assert request(viewer,'list')['tasks']==[]
assert sql(f"""
 SET ROLE alpha_test;
 DO $$ BEGIN
   PERFORM ah.request('{admin}','publish',jsonb_build_object('id','{tid}'));
   RAISE EXCEPTION 'summary-only publication succeeded';
 EXCEPTION WHEN SQLSTATE 'P0409' THEN NULL;
 END $$;
""") == ''
assert request(admin,'list')['tasks'][0]['summary']['samples']==report['samples']
assert request(viewer,'list')['tasks']==[]
assert request(viewer2,'list')['tasks']==[]
assert sql('select count(*) from ah.artifact')=='1'
assert sql('select count(*) from ah.publication')=='0'
sql(f"update ah.credential set revoked=true where fingerprint='{viewer}'")
assert request(viewer,'list')=={'error':403}
for workspace, actor in [(w,admin),(w2,admin2)]:
    request(actor,'submit',experiment=register(workspace,'HOLDOUT',1 if workspace==w else 2),key='holdout-test')
assert request(worker,'claim')=={}
with ThreadPoolExecutor(2) as pool:
    reveals = list(pool.map(lambda a:request(a,'claim'),[validator,validator2]))
assert reveals.count({'error':409})==1 and sql('select count(*) from ah.holdout_use')=='1'
print('PASS: 100 submissions, collision, competing leases, expiry, stale write, replay, review, revocation, overlapping holdout')
assert int(sql('select ah.project_events()'))>0
assert sql('select ah.project_events()')=='0'
assert sql('select count(*) from ah.inbox')==sql('select count(*) from ah.outbox')
assert sql('select count(*) from ah.task_activity')==sql('select count(*) from ah.task')
cancelled=request(admin,'submit',experiment=register(w,'TRAIN'),key='cancel-key')['id']
assert request(worker,'claim')['id']==cancelled
assert request(admin,'cancel',id=cancelled)['id']==cancelled
assert request(worker,'complete',id=cancelled,epoch=1,summary=report)=={'error':409}
sql(f"update ah.task set lease_until=now() where id='{cancelled}'")
assert request(worker,'claim')=={}
assert sql(f"select state from ah.task where id='{cancelled}'")=='CANCELLED'
print('PASS: projected once, cancellation fences completion, expired cancellation reclaimed')

# A distinct registered plan/dataset permits XAUUSD only, not any reported subset or extra key.
gold = dict(report, symbols=['XAUUSD'], input_sha256=uuid.uuid4().hex * 2,
            results={'XAUUSD': report['results']['XAUUSD']})
e3, v3 = uid(), uid()
sql(f"""insert into ah.dataset_version values('{w}','{v3}','{gold["input_sha256"]}',
'SYNTHETIC','{family}',1,100);
insert into ah.experiment(workspace_id,id,version_id,plan_sha,approved,symbols)
values('{w}','{e3}','{v3}','{'c'*64}',true,ARRAY['XAUUSD']);""")
tid3 = request(admin, 'submit', experiment=e3, key='gold-test')['id']
claimed = request(worker, 'claim')
assert claimed == dict(id=tid3, epoch=1, symbols=['XAUUSD'], input=gold['input_sha256'], plan='c'*64)
gold_lease = dict(id=tid3, epoch=1)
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
    assert request(worker, 'complete', summary=bad, **gold_lease) == {'error': 400}
    assert sql(f"select state from ah.task where id='{tid3}'") == 'RUNNING'
assert request(worker, 'complete', summary=gold, **gold_lease) == {'id': tid3}
assert request(worker, 'complete', summary=gold, **gold_lease) == {'id': tid3}
assert request(worker, 'complete', summary=dict(gold, samples=gold['samples']+1), **gold_lease) == {'error': 409}
assert sql(f"select sha256=encode(sha256(convert_to(summary::text,'UTF8')),'hex') from ah.artifact where task_id='{tid3}'") == 't'
summaries = {row['id']: row['summary'] for row in request(admin, 'list')['tasks']}
assert list(summaries[tid3]['results']) == ['XAUUSD']
print('PASS: registered XAUUSD universe, typed receipt, canonical digest, replay fencing')
