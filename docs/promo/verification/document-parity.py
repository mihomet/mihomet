from pathlib import Path
from urllib.parse import urlparse,unquote
from bs4 import BeautifulSoup
import markdown,json,re,subprocess
root=Path.cwd();checks=[]
for language,md,html in [('ru','docs/quick-start.ru.md','docs/quick-start.html'),('en','docs/quick-start.md','docs/en/quick-start.html')]:
 m=BeautifulSoup(markdown.markdown((root/md).read_text(),extensions=['sane_lists']),'html.parser')
 h=BeautifulSoup((root/html).read_text(),'html.parser').select_one('main')
 h.select_one('nav.guide-nav').decompose()
 plain=lambda s:' '.join(s.stripped_strings)
 assert plain(m)==plain(h),(language,'text parity')
 checks.append({'language':language,'markdown_html_text_identical':True,'headings':len(m.select('h2')),'lists':len(m.select('ol,ul'))})
assert [h.get('id') for h in BeautifulSoup((root/'docs/index.html').read_text(),'html.parser').select('h2')]==[h.get('id') for h in BeautifulSoup((root/'docs/en/index.html').read_text(),'html.parser').select('h2')]
# Pin all direct APK payloads to the actual published release asset inventory.
release=json.loads((root/'docs/promo/evidence-2026-12-11/release-evidence.json').read_text())
assets={a['browser_download_url']:a for a in release['assets'] if a['name'].endswith('.apk')}
for page in ['docs/index.html','docs/en/index.html']:
 s=BeautifulSoup((root/page).read_text(),'html.parser');links=[a['href'] for a in s.select('a[href]') if a['href'].endswith('.apk')]
 assert len(links)==4 and set(links)==set(assets),page
 hashes=[c.text.strip() for c in s.select('.checksums code')];assert set(hashes)==set(a['digest'].split(':')[1] for a in assets.values())
 checks.append({'page':page,'release_download_links_match':True,'digests_match':True})
# Local markdown link paths in modified guides and READMEs must resolve in this checkout.
local=[]
for name in ['README.md','README.ru.md','docs/quick-start.md','docs/quick-start.ru.md']:
 for target in re.findall(r'\]\(([^)\s]+)\)',(root/name).read_text()):
  url=urlparse(target)
  if url.scheme or not url.path:continue
  path=(root/name).parent/unquote(url.path)
  assert path.exists(),(name,target)
  local.append({'file':name,'target':target,'exists':True})
report={'checks':checks,'local_markdown_links':local,'passed':True,'scope':'Semantic RU/EN headings and exact Markdown/HTML text parity; released download links and digest values; local Markdown paths.'}
(root/'docs/promo/evidence-2026-12-11/document-parity.json').write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n')
print(json.dumps({'passed':True,'parity_cases':len(checks),'local_markdown_links':len(local)},ensure_ascii=False))
