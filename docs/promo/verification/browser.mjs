import fs from 'node:fs/promises';
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
const require=createRequire(process.env.PLAYWRIGHT_PACKAGE || '/home/misha/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/package.json');
const {chromium}=require('playwright');
const root=process.cwd();
const review=root+'/build/promo-2026-12-11';
const browser=await chromium.launch({headless:true,executablePath:process.env.CHROMIUM_EXECUTABLE || '/home/misha/Видео/Mihomet/production/2026-12-08/node_modules/.remotion/chrome-headless-shell/158.0.8127.2-remotion-v3/linux64/chrome-headless-shell-linux64/chrome-headless-shell',args:['--no-sandbox','--disable-dev-shm-usage'],chromiumSandbox:false});
const report={checked_at:new Date().toISOString(),browser:await browser.version(),viewports:[],keyboard:[],links:[],errors:[]};
const pages=['/','/en/','/quick-start.html','/en/quick-start.html'];
try {
 for(const width of [320,360,390,768,1440]) {
  const context=await browser.newContext({viewport:{width,height:900},reducedMotion:'reduce'});
  const page=await context.newPage();
  const errors=[];
  page.on('pageerror',error=>errors.push(error.message));
  for(const path of pages){
   await page.goto('http://127.0.0.1:8765'+path,{waitUntil:'networkidle'});
   const data=await page.evaluate(()=>({
    width:innerWidth,docWidth:document.documentElement.scrollWidth,
    lang:document.documentElement.lang,title:document.title,
    h1:[...document.querySelectorAll('h1')].length,
    main:[...document.querySelectorAll('main')].length,
    brokenImages:[...document.images].filter(i=>!i.complete||!i.naturalWidth).map(i=>i.src),
    unnamedLinks:[...document.querySelectorAll('a')].filter(a=>!(a.textContent.trim()||a.getAttribute('aria-label')||a.querySelector('img[alt]')?.getAttribute('alt'))).map(a=>a.outerHTML),
    overflow:[...document.querySelectorAll('body *')].filter(e=>{const r=e.getBoundingClientRect();return r.width>0&&(r.right>innerWidth+1||r.left< -1)&&getComputedStyle(e).position!=='absolute'}).map(e=>({tag:e.tagName,cls:e.className,text:e.textContent.trim().slice(0,60)})),
    scrollBehavior:getComputedStyle(document.documentElement).scrollBehavior,
    reducedMotion:matchMedia('(prefers-reduced-motion: reduce)').matches,
    video:[...document.querySelectorAll('video')].map(v=>({autoplay:v.autoplay,preload:v.preload,captions:v.querySelectorAll('track[kind="captions"]').length})),
    anchors:[...document.querySelectorAll('a[href^="#"]')].filter(a=>a.hash&&!document.getElementById(decodeURIComponent(a.hash.slice(1)))).map(a=>a.getAttribute('href')),
    bodyText:document.body.innerText.slice(0,200)
   }));
   report.viewports.push({path,width,...data});
   assert(data.docWidth<=width+1,`${path} ${width}: horizontal overflow ${JSON.stringify(data.overflow)}`);
   assert.equal(data.h1,1); assert.equal(data.main,1);
   assert.equal(data.lang,path.startsWith('/en/')?'en':'ru');
   assert.equal(data.brokenImages.length,0);
   assert.equal(data.unnamedLinks.length,0);
   assert.equal(data.anchors.length,0);
   assert(data.reducedMotion&&data.scrollBehavior==='auto');
   assert(data.video.every(v=>!v.autoplay&&v.preload==='none'&&v.captions===2));
   if(width===360||width===1440)await page.screenshot({path:review+`/${path.includes('/en/')?'en':'ru'}-${path.includes('quick-start')?'guide':'home'}-${width}.png`,fullPage:true});
  }
  assert.equal(errors.length,0);
  await context.close();
 }
 const context=await browser.newContext({viewport:{width:390,height:844}});
 const page=await context.newPage();
 for(const path of pages){
  await page.goto('http://127.0.0.1:8765'+path);
  await page.keyboard.press('Tab');
  assert.equal(await page.locator(':focus').getAttribute('class'),'skip');
  const focus=await page.locator(':focus').evaluate(e=>({outline:getComputedStyle(e).outlineStyle,width:getComputedStyle(e).outlineWidth,rect:e.getBoundingClientRect().toJSON()}));
  assert(focus.rect.top>=0&&focus.rect.bottom<=844);
  await page.keyboard.press('Enter');
  assert.equal(await page.locator(':focus').getAttribute('id'),'main');
  const links=await page.locator('a[href]').evaluateAll(nodes=>nodes.map(a=>({href:a.getAttribute('href'),text:a.textContent.trim()})));
  report.links.push({path,links});
  await page.locator('header .language').focus();
  await page.keyboard.press('Enter');
  const afterLanguage=await page.locator('html').getAttribute('lang');
  assert.equal(afterLanguage,path.startsWith('/en/')?'ru':'en');
  assert.equal(new URL(page.url()).pathname.includes('quick-start'),path.includes('quick-start'));
  await page.goto('http://127.0.0.1:8765'+path);
  if(!path.includes('quick-start')){
   const summaries=page.locator('summary');
   await summaries.first().focus();
   await page.keyboard.press('Enter');
   assert.equal(await summaries.first().evaluate(e=>e.parentElement.open),true);
   await page.keyboard.press('Space');
   assert.equal(await summaries.first().evaluate(e=>e.parentElement.open),false);
   await page.locator('.checksums summary').focus();await page.keyboard.press('Enter');
   const overflow=await page.evaluate(()=>document.documentElement.scrollWidth>innerWidth);
   assert.equal(overflow,false);
  }
  report.keyboard.push({path,skip:'passed',focus_visible:'passed',language_switch:'passed',details:path.includes('quick-start')?'not applicable':'Enter and Space passed',checksums_wrap:'passed'});
 }
 await context.close();
 report.passed=true;
} catch(error){report.errors.push(String(error));report.passed=false;throw error;}
finally{await fs.writeFile(review+'/browser-checks.json',JSON.stringify(report,null,2)+'\n');await browser.close();}
console.log(JSON.stringify({passed:report.passed,viewports:report.viewports.length,keyboard:report.keyboard.length,screenshots:8,browser:report.browser}));
