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
    denied = call('/api/research/tasks/'+task['id']+'/publish',409,'POST')
    assert '独立核验' in denied['error']
    assert not call('/api/research',viewer=True)['tasks']
    print('PASS: synthetic reconciliation and summary-only publication denied')


if __name__=='__main__':
    {'submit':submit,'review':review}[sys.argv[1]]()
