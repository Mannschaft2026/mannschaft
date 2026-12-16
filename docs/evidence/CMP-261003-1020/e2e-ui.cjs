const L=require('./lib.cjs');const fs=require('fs');
const R={};const shot=(p,n)=>p.screenshot({path:L.EV+n,fullPage:false});
async function txt(p){return (await p.locator('main').innerText().catch(()=>'' )).replace(/\s+/g,' ').slice(0,600)}
async function toasts(p){return (await p.locator('.p-toast-message').allInnerTexts().catch(()=>[])).map(s=>s.replace(/\s+/g,' '))}
async function pin(page,cid,storage){await page.goto(L.FE+'/admin/proxy-desk',{waitUntil:'domcontentloaded'});
 await page.waitForSelector('text=住民をピン留め, text=ピン留め解除',{timeout:60000}).catch(()=>{});await page.waitForTimeout(3000);
 const un=page.getByRole('button',{name:/ピン留めを解除|解除/});if(await un.count()){await un.first().click();await page.waitForTimeout(500)}
 await page.locator('main input[type=text], main input:not([type])').last().fill(storage);
 await page.locator('div[role=button]',{hasText:'代理入力同意書 #'+cid}).click();
 await page.getByRole('button',{name:'住民をピン留め'}).click();await page.waitForTimeout(800);}
const SLUG={264:'p3616-org-a',265:'p3616-org-a',266:'p3616-org-b'},TITLE={264:'p3616-公開アンケートA',265:'p3616-他人の下書き',266:'p3616-公開アンケートB'};
async function spa(page,path){await page.evaluate(p=>document.querySelector('#__nuxt').__vue_app__.config.globalProperties.$router.push(p),path);await page.waitForTimeout(6000);}
async function answer(page,net,sid,qid,text,viaList){if(viaList){await spa(page,'/organizations/'+SLUG[sid]+'/surveys');{const later=page.getByRole('button',{name:'あとで決める'});if(await later.count()){await later.first().click();await page.waitForTimeout(800)}}await page.getByText(TITLE[sid]).first().click();await page.waitForURL(/\/surveys\/\d+/);}else{await spa(page,'/surveys/'+sid+'?scope=ORGANIZATION&scopeSlug='+SLUG[sid]);}await page.waitForTimeout(5000);
 {const cta=page.getByRole('button',{name:'このアンケートに回答する'});if(await cta.count()){await cta.first().click();await page.waitForTimeout(1500)}}
 const ta=page.locator('[data-testid=response-text-'+qid+']');const has=await ta.count();let status=null,body=null;
 if(has){await ta.fill(text);const [resp]=await Promise.all([page.waitForResponse(r=>r.url().includes('/api/v1/surveys/'+sid+'/responses')&&r.request().method()==='POST',{timeout:30000}),page.locator('[data-testid=survey-response-submit]').click()]);status=resp.status();body=(await resp.text()).slice(0,300);await page.waitForTimeout(1500)}
 return {hasForm:!!has,status,body,toasts:await toasts(page),main:await txt(page),url:page.url()}}
(async()=>{const b=await L.launch();
// ===== 正: 代理者 adm =====
{const {page,net}=await L.session(b,'adm');const hdr=[];page.on('request',r=>{if(r.url().includes('/responses'))hdr.push(r.method()+' '+r.url().replace(/^https?:\/\/[^/]+/,'')+' X-Proxy-For-User-Id='+(r.headers()['x-proxy-for-user-id']||'-')+' consent='+(r.headers()['x-proxy-consent-id']||'-'))});const meBodies=[];page.on('response',async r=>{if(r.url().includes('/responses/me')){try{meBodies.push((await r.text()).slice(0,300))}catch{}}});
 await pin(page,6,'棚A-1 p3616');await shot(page,'01-adm-desk-pinned-consent6.png');R.adm_desk=await txt(page);
 const a=await answer(page,net,264,218,'p3616-代理回答（本人991970分・UI）',true);await shot(page,'02-adm-proxy-submit-264.png');R.adm_submit=a;
 await spa(page,'/organizations/p3616-org-a/surveys');await page.getByText('p3616-公開アンケートA').first().click();await page.waitForTimeout(7000);await shot(page,'03a-adm-proxy-revisit-264-spa.png');R.adm_revisit=await txt(page);R.adm_me_bodies_spa=[...meBodies];
 await page.reload({waitUntil:'domcontentloaded'});await page.waitForTimeout(8000);await shot(page,'03b-adm-after-reload-264-pin-lost.png');R.adm_after_reload=await txt(page);R.adm_me_bodies_all=[...meBodies];
 R.adm_net_me=net.filter(s=>s.includes('/responses'));
 // 範囲外（出欠のみ同意 #7）
 await pin(page,7,'棚A-2 p3616');const o=await answer(page,net,264,218,'p3616-範囲外');await shot(page,'04-adm-proxy-outofscope-consent7.png');R.adm_oos=o;
 // 別テナント本人（#9, 組合B）
 await pin(page,9,'棚B-1 p3616');const x=await answer(page,net,264,218,'p3616-他組合本人');await shot(page,'05-adm-proxy-othertenant-consent9-survey264.png');R.adm_xt=x;
 const x2=await answer(page,net,266,220,'p3616-他組合アンケート');await shot(page,'06-adm-proxy-othertenant-survey266.png');R.adm_xt266=x2;
 // 他人の下書き（#6）
 await pin(page,6,'棚A-1 p3616');const d=await answer(page,net,265,219,'p3616-下書き');await shot(page,'07-adm-proxy-others-draft-265.png');R.adm_draft=d;
 await page.goto(L.FE+'/admin/proxy-desk',{waitUntil:'domcontentloaded'});await page.waitForTimeout(3000);const un=page.getByRole('button',{name:/解除/});if(await un.count())await un.first().click();
 R.adm_hdr=hdr;R.adm_net=net.filter(s=>s.includes('/surveys/')||s.includes('proxy'));await page.context().close();}
// ===== 負: PROXY_INPUT_EXECUTE なし noperm（チームADMINだが組合MEMBER）=====
{const {page,net}=await L.session(b,'noperm');const hdr2=[];page.on('request',r=>{if(r.url().includes('/responses'))hdr2.push(r.method()+' '+r.url().replace(/^https?:\/\/[^/]+/,'')+' X-Proxy-For-User-Id='+(r.headers()['x-proxy-for-user-id']||'-'))});
 await pin(page,8,'棚A-3 p3616');await shot(page,'08-noperm-desk-pinned-consent8.png');
 const n=await answer(page,net,264,218,'p3616-権限なし');await shot(page,'09-noperm-proxy-submit-264.png');R.noperm=n;R.noperm_hdr=hdr2;R.noperm_net=net.filter(s=>s.includes('/surveys/')||s.includes('proxy'));await page.context().close();}
// ===== 負: 一般メンバー mem / 他テナント管理者 admb の URL 直打ち =====
for(const u of ['mem','admb']){const {page,net}=await L.session(b,u);
 const nav=await page.locator('aside, nav').first().innerText().catch(()=>'');R[u+'_nav_has_proxy']=/代理入力/.test(nav);
 await page.goto(L.FE+'/admin/proxy-desk',{waitUntil:'domcontentloaded'});await page.waitForTimeout(6000);
 R[u+'_desk']={url:page.url(),toasts:await toasts(page),main:await txt(page)};await shot(page,'10-'+u+'-direct-proxy-desk.png');
 if(u==='admb'){await page.goto(L.FE+'/surveys/264?scope=ORGANIZATION&scopeSlug=p3616-org-a',{waitUntil:'domcontentloaded'});await page.waitForTimeout(6000);R.admb_264={url:page.url(),main:await txt(page)};await shot(page,'11-admb-direct-survey264.png')}
 await page.context().close();}
// ===== 本人 subj: 自分の回答として見える =====
{const {page,net}=await L.session(b,'subj');await page.goto(L.FE+'/organizations/p3616-org-a/surveys',{waitUntil:'domcontentloaded'});await page.waitForTimeout(6000);R.subj_list=await txt(page);await shot(page,'12a-subj-org-survey-list.png');
 page.on('response',async r=>{if(r.url().includes('/responses/me')){R.subj_me_body=(await r.text()).slice(0,400)}});
 await page.goto(L.FE+'/surveys/264?scope=ORGANIZATION&scopeSlug=p3616-org-a',{waitUntil:'domcontentloaded'});await page.waitForTimeout(7000);R.subj_264=await txt(page);await shot(page,'12-subj-survey264-already-responded.png');
 R.subj_net=net.filter(s=>s.includes('/surveys/'));await page.context().close();}
// ===== 無関係メンバー mem: 自分は未回答 =====
{const {page,net}=await L.session(b,'mem');await page.goto(L.FE+'/surveys/264?scope=ORGANIZATION&scopeSlug=p3616-org-a',{waitUntil:'domcontentloaded'});await page.waitForTimeout(7000);R.mem_264=await txt(page);await shot(page,'13-mem-survey264-not-responded.png');await page.context().close();}
await b.close();fs.writeFileSync(L.EV+'ui-e2e-result.json',JSON.stringify(R,null,1));console.log(JSON.stringify(R,null,1));
})().catch(e=>{console.error('ERR',e.stack);process.exit(1)});