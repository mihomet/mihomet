from pathlib import Path
from concurrent.futures import ThreadPoolExecutor
from urllib.parse import urljoin,urlparse,unquote,urlsplit,urlunsplit
import urllib.request,urllib.error,json,re
from bs4 import BeautifulSoup
root=Path.cwd()
report={'local':[],'external':[],'failures':[]}
external=set()
for relative in ['docs/index.html','docs/en/index.html','docs/quick-start.html','docs/en/quick-start.html']:
 p=root/relative
 soup=BeautifulSoup(p.read_text(),'html.parser')
 ids=[x['id'] for x in soup.select('[id]')]
 assert len(ids)==len(set(ids)),relative
 for e in soup.select('[href], [src], [poster]'):
  for attr in ['href','src','poster']:
   value=e.get(attr)
   if not value: continue
   parsed=urlparse(value)
   if parsed.scheme in ('http','https'):
    if e.name=='a':external.add(value)
    continue
   if parsed.scheme:continue
   target=(p.parent/unquote(parsed.path)).resolve() if parsed.path else p
   if target.is_dir():target=target/'index.html'
   ok=target.is_file()
   if ok and parsed.fragment and target.suffix=='.html':
    ok=BeautifulSoup(target.read_text(),'html.parser').find(id=unquote(parsed.fragment)) is not None
   report['local'].append({'page':relative,'target':value,'ok':ok})
   if not ok:report['failures'].append({'page':relative,'target':value})
# Validate direct assets without downloading APK bodies, and source docs at tagged URLs.
def check(url):
 request=urllib.request.Request(url,method='HEAD',headers={'User-Agent':'Mihomet-local-link-check'})
 try:
  with urllib.request.urlopen(request,timeout=25) as response:return {'url':url,'status':response.status,'final_url':urlunsplit(urlsplit(response.url)._replace(query='',fragment='')),'ok':response.status<400}
 except urllib.error.HTTPError as error:
  return {'url':url,'status':error.code,'ok':False}
 except Exception as error:return {'url':url,'error':str(error),'ok':False}
with ThreadPoolExecutor(max_workers=3) as pool:
 report['external']=list(pool.map(check,sorted(external)))
report['failures'] += [e for e in report['external'] if not e['ok']]
report['passed']=not report['failures']
(root/'build/promo-2026-12-11/link-checks.json').write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n')
print(json.dumps({'passed':report['passed'],'local_checks':len(report['local']),'external_checks':len(report['external']),'failures':report['failures']},ensure_ascii=False))
