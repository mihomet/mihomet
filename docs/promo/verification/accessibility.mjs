import fs from 'node:fs/promises';
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
const require=createRequire(process.env.PLAYWRIGHT_PACKAGE || '/home/misha/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/package.json');
const {chromium}=require('playwright');
const browser=await chromium.launch({headless:true,executablePath:process.env.CHROMIUM_EXECUTABLE || '/home/misha/Видео/Mihomet/production/2026-12-08/node_modules/.remotion/chrome-headless-shell/158.0.8127.2-remotion-v3/linux64/chrome-headless-shell-linux64/chrome-headless-shell',args:['--no-sandbox','--disable-dev-shm-usage']});
const report={checked_at:new Date().toISOString(),scope:'Computed text/background contrast; 200% text-size stress; 320 CSS px reflow covered separately. No screen-reader claim.',contrast:[],text_resize:[],failures:[]};
try{
 for(const path of ['/','/en/','/quick-start.html','/en/quick-start.html']){
  const page=await browser.newPage({viewport:{width:1280,height:900},reducedMotion:'reduce'});
  await page.goto('http://127.0.0.1:8765'+path);
  await page.locator('details').evaluateAll(nodes=>nodes.forEach(n=>n.open=true));
  const contrast=await page.evaluate(()=>{
   const rgb=(c)=>c.match(/[\d.]+/g)?.map(Number)||[0,0,0,0];
   const blend=(fg,bg)=>{const a=fg[3]??1;return fg.slice(0,3).map((v,i)=>v*a+bg[i]*(1-a))};
   const luminance=c=>c.map(v=>{v/=255;return v<=.04045?v/12.92:((v+.055)/1.055)**2.4}).reduce((s,v,i)=>s+v*[.2126,.7152,.0722][i],0);
   const background=e=>{const chain=[];while(e){chain.unshift(rgb(getComputedStyle(e).backgroundColor));e=e.parentElement}return chain.reduce((bg,fg)=>blend(fg,bg),[255,255,255])};
   const walker=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT);const checks=[];let node;
   while(node=walker.nextNode()){
    const text=node.textContent.trim();const e=node.parentElement;if(!text||!e||e.closest('[aria-hidden="true"],script,style'))continue;
    const s=getComputedStyle(e);if(!e.getClientRects().length||s.visibility==='hidden'||Number(s.opacity)===0)continue;
    const bg=background(e),fg=blend(rgb(s.color),bg);const l=[luminance(bg),luminance(fg)].sort((a,b)=>a-b);const ratio=(l[1]+.05)/(l[0]+.05);
    const size=parseFloat(s.fontSize),weight=parseInt(s.fontWeight)||400;const threshold=size>=24||(size>=18.66&&weight>=700)?3:4.5;
    checks.push({text:text.slice(0,70),ratio:Math.round(ratio*100)/100,threshold,color:s.color,background:bg});
   }
   return {count:checks.length,minimum:Math.min(...checks.map(c=>c.ratio)),failures:checks.filter(c=>c.ratio<c.threshold)};
  });
  report.contrast.push({path,...contrast});
  if(contrast.failures.length)report.failures.push({path,kind:'contrast',details:contrast.failures});
  await page.evaluate(()=>{
   const sizes=[...document.querySelectorAll('body *')].map(e=>{const s=getComputedStyle(e);return {e,size:parseFloat(s.fontSize),height:parseFloat(s.lineHeight)}});
   for(const {e,size,height} of sizes){e.style.fontSize=size*2+'px';if(Number.isFinite(height))e.style.lineHeight=height*2+'px';}
  });
  const resize=await page.evaluate(()=>({width:innerWidth,docWidth:document.documentElement.scrollWidth,overflow:[...document.querySelectorAll('body *')].filter(e=>{const r=e.getBoundingClientRect();return r.width>0&&(r.right>innerWidth+1||r.left< -1)&&getComputedStyle(e).position!=='absolute'}).map(e=>({tag:e.tagName,cls:e.className,text:e.textContent.trim().slice(0,70)}))}));
  report.text_resize.push({path,...resize});
  if(resize.docWidth>resize.width+1)report.failures.push({path,kind:'text-resize',details:resize});
  await page.screenshot({path:'build/promo-2026-12-11/'+(path.includes('/en')?'en':'ru')+'-'+(path.includes('quick')?'guide':'home')+'-text200.png',fullPage:true});
  await page.close();
 }
 report.passed=report.failures.length===0;
 await fs.writeFile('build/promo-2026-12-11/accessibility-checks.json',JSON.stringify(report,null,2)+'\n');
 console.log(JSON.stringify(report,null,2));
 assert(report.passed);
} finally{await browser.close();}
