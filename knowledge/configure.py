"""Connect TingCue to its personal loopback WeKnora Lite instance."""
import json
import os
import secrets
from pathlib import Path
from urllib import error, request

root = Path(__file__).resolve().parent
runtime = root / '.runtime'
base = 'http://127.0.0.1:4185'
env = root.parent / 'backend' / '.env'
os.umask(0o077)
runtime.mkdir(exist_ok=True)
client = request.build_opener(request.ProxyHandler({}))

def api(path, body=None, token=None):
    headers = {'Content-Type':'application/json'}
    if token:
        headers['Authorization'] = 'Bearer ' + token
    req = request.Request(base + '/api/v1' + path, None if body is None else json.dumps(body).encode(), headers)
    with client.open(req, timeout=10) as response:
        return json.load(response)

account = runtime / 'owner.json'
if not account.exists():
    account.write_text(json.dumps({'username':'TingCue','email':'owner@tingcue.local','password':secrets.token_urlsafe(20)+'2a!'}))
owner = json.loads(account.read_text())
try:
    login = api('/auth/login', owner)
except error.HTTPError as exc:
    if exc.code not in (400,401,403,404): raise
    api('/auth/register',owner)
    login = api('/auth/login',owner)
token = login['token']
tenant = login['active_tenant']['id']
kbs = api('/knowledge-bases',token=token)['data'] or []
kb = next((k for k in kbs if k['name']=='TingCue'),None)
if not kb:
    kb = api('/knowledge-bases', {'name':'TingCue','type':'document','description':'TingCue session notes',
        'indexing_strategy':{'vector_enabled':False,'keyword_enabled':False,'wiki_enabled':False,'graph_enabled':False}}, token)['data']
settings = env.read_text() if env.exists() else ''
if not any(l.startswith('WEKNORA_API_KEY=') for l in settings.splitlines()):
    access = api('/tenants/'+str(tenant)+'/api-keys',{'name':'TingCue backend','knowledge_base_ids':[kb['id']],
        'capabilities':['ingest','retrieve']},token)['data']['token']
    with env.open('a') as f:
        f.write('\nWEKNORA_URL='+base+'\nWEKNORA_KB_ID='+kb['id']+'\nWEKNORA_API_KEY='+access+'\n')
print('WeKnora ready:', kb['name'], 'at', base)
