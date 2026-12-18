import fs from 'node:fs/promises';
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
const require=createRequire(process.env.PLAYWRIGHT_PACKAGE || import.meta.url);
const {chromium}=require('playwright');
const browser=await chromium.launch({headless:true,executablePath:process.env.CHROMIUM_EXECUTABLE || undefined,args:['--no-sandbox','--disable-dev-shm-usage']});
const report={checked_at:new Date().toISOString(),keyboard:[],video:[],errors:[]};
try{
 for(const path of ['/','/en/','/quick-start.html','/en/quick-start.html']){
  const page=await browser.newPage({viewport:{width:360,height:800},reducedMotion:'reduce'});
  await page.goto('http://127.0.0.1:8765'+path);
  const visited=[];
  for(let i=0;i<80;i++){
   await page.keyboard.press('Tab');
   const focused=await page.evaluate(()=>{const e=document.activeElement;if(e===document.body)return null;const s=getComputedStyle(e),r=e.getBoundingClientRect();return {tag:e.tagName,text:(e.textContent||e.getAttribute('aria-label')||'').trim().slice(0,70),href:e.getAttribute('href'),outline:s.outlineStyle,outlineWidth:parseFloat(s.outlineWidth),top:r.top,bottom:r.bottom}});
   if(!focused)break;
   if(visited.length&&focused.text===visited[0].text&&focused.href===visited[0].href)break;
   assert(focused.outline!=='none'&&focused.outlineWidth>=2,JSON.stringify({path,focused}));
   assert(focused.top>=-1&&focused.bottom<=801,JSON.stringify({path,focused}));
   visited.push(focused);
  }
  assert(visited.length>=12);
  report.keyboard.push({path,count:visited.length,visible_focus_for_all:true,focus_in_viewport:true,sequence:visited.map(v=>({tag:v.tag,text:v.text,href:v.href}))});
  if(!path.includes('quick-start')){
   await page.locator('#import-demo summary').focus();await page.keyboard.press('Enter');
   const cues=await page.evaluate(async()=>{
    const video=document.querySelector('video');for(const track of video.textTracks)track.mode='hidden';
    await video.play();video.pause();
    return {currentTime:video.currentTime,readyState:video.readyState,duration:video.duration,width:video.videoWidth,height:video.videoHeight,tracks:[...video.textTracks].map(t=>({language:t.language,label:t.label,cues:t.cues?.length||0,first:t.cues?.[0]?.text}))};
   });
   assert(cues.duration>23&&cues.duration<25);assert(cues.width===1080&&cues.height===1920);assert(cues.tracks.length===2&&cues.tracks.every(t=>t.cues>0));
   report.video.push({path,...cues});
  }
  await page.close();
 }
 report.passed=true;
}catch(error){report.passed=false;report.errors.push(String(error));throw error}
finally{await fs.writeFile('build/promo-2026-12-11/keyboard-video-checks.json',JSON.stringify(report,null,2)+'\n');await browser.close();}
console.log(JSON.stringify({passed:report.passed,keyboard_pages:report.keyboard.length,video_cases:report.video.length}));
