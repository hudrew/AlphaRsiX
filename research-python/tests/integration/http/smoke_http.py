"""Isolated demo only. Run against a new synthetic workspace via the local Nginx."""
import http.client
import json
import os
import sys
from pathlib import Path


def call(path, status=200, method='GET', body=None, viewer=False, headers=None):
    token = os.environ['VIEWER_API_TOKEN' if viewer else 'ADMIN_API_TOKEN']
    client = http.client.HTTPConnection('127.0.0.1',8088,timeout=10)
    client.request(method,path,body=json.dumps(body) if body else None,headers={
        'Authorization':'Bearer '+token,'Content-Type':'application/json',**(headers or {})})
    response = client.getresponse()
    raw = response.read()
    assert response.status==status, (response.status,path,raw[:120])
    return json.loads(raw) if response.getheader('Content-Type','').startswith('application/json') else raw


def submit():
    for route in 'dashboard mt5-trading mt5-backtest intel matrix chart indicators calendar alerts scorecard tasks data external-sources instruments engine-config ai-center system research'.split():
        assert b'AlphaRsiX' in call('/'+route)
    schema = call('/api/system/schema')
    schema = schema.get('data', schema)
    assert schema['path']=='classpath:db/schema.sql' and 't_instrument_spec' in schema['sql']
    assert not call('/api/research',viewer=True)['tasks']
    listing = call('/api/research')
    assert listing['manage'] and len(listing['experiments'])==1
    exp = listing['experiments'][0]
    body, headers = dict(experiment=exp), {'Idempotency-Key':exp}
    call('/api/research/tasks',403,'POST',body,True,headers)
    call('/api/research/tasks',403,'POST',body,headers={'Origin':'https://invalid.example',**headers})
    call('/api/research/worker',403,'POST',dict(action='claim'))
    a = call('/api/research/tasks',200,'POST',body,headers=headers)
    assert a == call('/api/research/tasks',200,'POST',body,headers=headers)
    assert call('/api/research')['tasks'][0]['state']=='QUEUED'
    print('PASS: 18 SPA paths, viewer/cross-origin/machine denials, authorized submit and retry')


def review():
    overview = call('/api/research')
    task = overview['tasks'][0]
    assert task['state']=='SUCCEEDED' and task['summary']['classification']=='SYNTHETIC', task
    assert not call('/api/research',viewer=True)['tasks']
    assert task['summary']['samples']==284
    for stats in task['summary']['results'].values():
        assert stats['A']==stats['B']+stats['C']+stats['D']
    call('/api/research/tasks/'+task['id']+'/publish',method='POST')
    assert call('/api/research',viewer=True)['tasks'][0]['summary']==task['summary']
    print('PASS: synthetic reconciliation, review, viewer visibility after approval')


def forged_summary():
    [report_path] = Path('/staging').glob('*/*/summary.json')
    task = call('/api/research')['tasks'][0]
    summary = json.loads(report_path.read_text(encoding='utf-8'))
    summary['samples'] += 1
    call('/api/research/worker', 409, 'POST',
         dict(action='complete', id=task['id'], epoch=task['lease_epoch'], summary=summary),
         headers={'X-Research-Key': os.environ['ALPHA_WORKER_KEY']})
    assert not call('/api/research', viewer=True)['tasks']
    print('PASS: server rejects a summary differing from the sealed report')


def tampered_publication():
    task = call('/api/research')['tasks'][0]
    call('/api/research/tasks/' + task['id'] + '/publish', 409, 'POST')
    assert not call('/api/research', viewer=True)['tasks']
    print('PASS: file substitution blocks publication')


if __name__=='__main__':
    {'submit': submit, 'review': review, 'forged': forged_summary, 'tampered': tampered_publication}[sys.argv[1]]()
