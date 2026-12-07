'use strict';
let autoDraftActive=null,autoDraftFinish=null,autoDraftAwaitingClose=null,autoDraftHooks=false,autoQuickSaving=false;
function autoBillState(){try{return window.Android?.autoBillStatus?JSON.parse(Android.autoBillStatus()):{}}catch(e){return {}}}
function autoBillStatusText(s){return !s.enabled?(s.systemEnabled||s.connected?'系统无障碍已开，但应用内识别已暂停':'应用内识别未开启'):s.connected?'应用内识别已开 · 无障碍服务已连接':s.systemEnabled?'系统已授权，但服务未连接，请关闭后重新开启无障碍':'应用内识别已开，等待系统无障碍授权'}
function autoBillCounts(s){try{const d=JSON.parse(s.diagnostic||'{}');return d.package?`窗口 ${d.windows||0} · 节点 ${d.nodes||0} · 可见 ${d.visible||0} · 文字 ${d.textChars||0} 字 · 描述 ${d.descriptionChars||0} 字 · 读取异常 ${d.readErrors||0} · ${s.capture||"尚未截图"}`:'尚无读取诊断'}catch(e){return '尚无读取诊断'}}
function autoBillRomHtml(s){
 const rp=s.romPermissions;if(!rp)return '';
 const bgText=rp.bgPopupAllowed==='granted'?'已允许':rp.bgPopupAllowed==='denied'?'未开启（建议允许，以便完整核对）':'未检测到';
 const batteryOptimization=rp.batteryOptimizationIgnored?'已忽略系统电池优化':'仍受系统电池优化';
 const batText=batteryOptimization+(rp.isMiuiOrHyperOs?'。请在小米省电策略中确认已设为“无限制”':'');
 const legacyChannelState=!rp.notificationsEnabled?'disabled':rp.urgentChannelHeadsUpReady===false?'downgraded':'ready';
 const channelText={
  not_created:'重要提醒渠道尚未创建',
  downgraded:'已开通知，但重要提醒渠道被降级',
  ready:rp.isMiuiOrHyperOs?'渠道重要性已就绪（请在设置确认开启“悬浮通知”）':'已开启（支持悬浮兜底提醒）',
  disabled:rp.notificationsEnabled?'重要提醒渠道已关闭':'未开启通知权限'
 };
 const notifyText=channelText[rp.urgentChannelState]||channelText[legacyChannelState];
 const title=rp.isMiuiOrHyperOs?`小米 / ${esc(rp.romName||'MIUI')} 专属权限自检`:`${esc(rp.romName||'系统')} 后台权限自检`;
 return `<div data-auto-rom><h3>${title}</h3>
<p data-rom-bg-status>后台弹出界面：${esc(bgText)} <button type="button" data-rom-bg>前往设置</button></p>
<p>自启动管理：建议允许后台自启动 <button type="button" data-rom-autostart>前往设置</button></p>
<p data-rom-battery-status>省电策略：${esc(batText)} <button type="button" data-rom-battery>前往设置</button></p>
<p data-rom-notify-status>悬浮通知兜底：${esc(notifyText)} <button type="button" data-rom-notify>前往设置</button></p></div>`;
}
function autoBillSettings(){const s=autoBillState();return `<section class="section"><h2>无感自动记账</h2><p>一次开启后后台常驻，支持微信、支付宝、云闪付、美团、京东、拼多多、抖音及淘宝/天猫支付与账单页，自动弹出原地可编辑浮窗。优先读页面文字，无文字时按需触发内置中文 OCR。确认后才入账。</p>${window.Android?`
<p data-auto-status role="status" aria-live="polite">${esc(autoBillStatusText(s))}</p>
<p data-auto-mode>${s.ocr?(s.sdk<30?'当前 Android 不支持自动截屏，页面文字与选图识别可用':'自动 OCR 已开启 · 模型已随安装包内置'):'自动 OCR 未开启；首次开启无感模式后生效'}</p>
<div class="settings-actions"><button data-auto-enable>${s.enabled&&s.ocr?'管理 / 恢复系统授权':'开启无感自动记账'}</button><button data-auto-disable>暂停全部识别</button></div>
<div data-auto-rom-wrap>${autoBillRomHtml(s)}</div>
<h3>最近识别状态</h3><p data-auto-diagnostic role="status" aria-live="polite">${esc(s.status||'尚未收到支付页面事件')}${s.statusAt?' · '+esc(new Date(s.statusAt).toLocaleTimeString('zh-CN')):''}</p><p data-auto-counts>${esc(autoBillCounts(s))}</p>
<div class="settings-actions"><button data-auto-copy>复制诊断</button><button data-auto-test>测试记账窗口</button><button data-auto-system>应用系统设置</button></div>
<h3>通知补充识别（可选）</h3><p data-auto-notice>${s.notifications?(s.notificationGranted?'支付通知补充已授权':'已开启，等待系统通知读取授权'):'未开启；自动 OCR 不依赖此项'}</p><div class="settings-actions"><button data-auto-notifications>${s.notifications?'关闭通知补充':'开启通知补充'}</button><button data-auto-image>识别已有截图（可选）</button></div>
<p>自动 OCR 只在受支持支付页连续两次无障碍文字为空时触发单次识别。密码、指纹及验证页自动跳过；图片和原文只在内存处理，不保存、不上传。</p>
<p>小米 / HyperOS 首次配置：开启无障碍后，建议在上方权限自检中允许自启动、后台弹出界面、省电无限制与重要悬浮通知。即使未开后台弹出，无障碍原地浮窗仍可直接在当前页编辑保存。</p>
<p>测试窗口使用 12.34 元虚构草稿，只验证弹出链路。2 分钟内同来源同金额账单仅作“可能重复”软提示，不会直接丢弃新支付。最多保留 20 笔待核对草稿，未保存即退出时保留草稿，重新打开可继续核对。无法判断类别时默认餐饮，核对时可修改。</p>`:'<p>此功能需要 Android APK；网页版支持手动记账和统计。</p>'}</section>`}
function bindRomButtons(){
 const bg=$('[data-rom-bg]'),autostart=$('[data-rom-autostart]'),battery=$('[data-rom-battery]'),notify=$('[data-rom-notify]');
 if(bg)bg.onclick=()=>Android.openBgPopupSettings?.();
 if(autostart)autostart.onclick=()=>Android.openAutoStartSettings?.();
 if(battery)battery.onclick=()=>Android.openBatterySettings?.();
 if(notify)notify.onclick=()=>Android.openNotificationSettings?.();
}
function bindAutoBill(){const yes=$('[data-auto-enable]'),no=$('[data-auto-disable]'),test=$('[data-auto-test]'),system=$('[data-auto-system]'),copy=$('[data-auto-copy]'),image=$('[data-auto-image]'),notifications=$('[data-auto-notifications]');if(yes)yes.onclick=()=>Android.configureAutoBill(true);if(no)no.onclick=()=>{Android.configureAutoBill(false);render();toast('自动识别已暂停')};if(test)test.onclick=()=>Android.testAutoBill?.();if(system)system.onclick=()=>Android.openAutoBillSystemSettings?.();if(copy)copy.onclick=()=>Android.copyAutoBillDiagnostic?.();if(image)image.onclick=()=>Android.readReceiptScreenshot?.();if(notifications)notifications.onclick=()=>{Android.configurePaymentNotifications?.(!autoBillState().notifications);render()};bindRomButtons()}
function refreshAutoBillStatus(){if(typeof page==='undefined'||page!=='settings'||!window.Android)return;const s=autoBillState(),status=$('[data-auto-status]'),detail=$('[data-auto-diagnostic]'),counts=$('[data-auto-counts]'),mode=$('[data-auto-mode]');if(status)status.textContent=autoBillStatusText(s);if(detail)detail.textContent=(s.status||'尚未收到支付页面事件')+(s.statusAt?' · '+new Date(s.statusAt).toLocaleTimeString('zh-CN'):'');if(counts)counts.textContent=autoBillCounts(s);if(mode)mode.textContent=s.ocr?(s.sdk<30?'当前 Android 不支持自动截屏，页面文字与选图识别可用':'自动 OCR 已开启 · 模型已随安装包内置'):'自动 OCR 未开启；首次开启无感模式后生效';const notice=$('[data-auto-notice]'),enable=$('[data-auto-enable]'),notifications=$('[data-auto-notifications]'),romWrap=$('[data-auto-rom-wrap]');if(notice)notice.textContent=s.notifications?(s.notificationGranted?'支付通知补充已授权':'已开启，等待系统通知读取授权'):'未开启；自动 OCR 不依赖此项';if(enable)enable.textContent=s.enabled&&s.ocr?'管理 / 恢复系统授权':'开启无感自动记账';if(notifications)notifications.textContent=s.notifications?'关闭通知补充':'开启通知补充';if(romWrap){romWrap.innerHTML=autoBillRomHtml(s);bindRomButtons()}}
function retryAutoDraftFinish(){
 if(!autoDraftFinish)return true;
 try{if(Android.finishAutoDraft?.(autoDraftFinish.id,autoDraftFinish.saved)!==true)return false;autoDraftFinish=null;return true}catch(e){return false}
}
function finishAutoDraft(saved){
 if(!autoDraftActive)return;
 autoDraftFinish={id:autoDraftActive.id,saved};autoDraftActive=null;
 if(!retryAutoDraftFinish())toast(saved?'账单已保存，草稿完成确认将重试':'取消确认暂未完成，草稿仍保留');
}
function bindAutoDraftReview(){
 if(autoDraftHooks)return;
 const dialogs=[$('#entryDialog'),$('#manageDialog')];
 autoDraftHooks=true;
 for(const dialog of dialogs)dialog?.addEventListener('close',()=>{
  if(autoDraftAwaitingClose===dialog)autoDraftAwaitingClose=null;
  if(!dialog.open&&autoDraftActive?.dialog===dialog)finishAutoDraft(false);
 });
}
function draftDateString(d){
 const raw=Number(d.occurredAt||d.created),dt=new Date(raw);
 return Number.isFinite(dt.getTime())&&dt.getTime()>0?dt.getFullYear()+'-'+String(dt.getMonth()+1).padStart(2,'0')+'-'+String(dt.getDate()).padStart(2,'0'):today();
}
function resolveAutoCategory(type,hint){
 const list=state.categories||[];
 if(hint){
  const byId=list.find(c=>c.id===hint&&c.type===type);if(byId)return byId.id;
  const byRootName=list.find(c=>!c.parentId&&c.name===hint&&c.type===type);if(byRootName)return byRootName.id;
  const byName=list.find(c=>c.name===hint&&c.type===type);if(byName)return byName.id;
 }
 const preferred=type==='income'?['收款','红包','其它','其他']:['餐饮','购物','其它','其他'];
 for(const name of preferred){
  const match=list.find(c=>c.type===type&&!c.parentId&&c.name===name);
  if(match)return match.id;
 }
 return list.find(c=>c.type===type&&!c.parentId)?.id||list.find(c=>c.type===type)?.id||'';
}
function autoAccountKeyword(hint){
 if(hint==='bank'||/银行|信用卡|储蓄卡|借记卡|贷记卡/.test(hint))return 'bank';
 if(hint==='wechat'||/微信|零钱/.test(hint))return 'wechat';
 if(hint==='alipay'||/支付宝|余额宝/.test(hint))return 'alipay';
 return '';
}
function resolveAutoAccount(d){
 const accounts=state.accounts||[];
 if(accounts.some(a=>a.id===d.account))return d.account;
 function match(rawHint){
  const hint=String(rawHint??'').trim().toLowerCase();
  if(!hint)return '';
  const keyword=autoAccountKeyword(hint);
  let namedMatch='',keywordMatch='',matchedLength=0;
  for(const a of accounts){
   const name=a.name.trim().toLowerCase(),id=a.id.toLowerCase();
   if(hint===name||hint===id)return a.id;
   const accountKey=autoAccountKeyword(name)||autoAccountKeyword(id);
   const matchesKeyword=!!keyword&&keyword===accountKey;
   if(matchesKeyword&&!keywordMatch)keywordMatch=a.id;
   if((!keyword||!accountKey||matchesKeyword)&&name.length>matchedLength&&(hint.includes(name)||name.includes(hint))){
    namedMatch=a.id;
    matchedLength=name.length;
   }
  }
  return namedMatch||keywordMatch;
 }
 return match(d.payMethod)||match(d.source)||accounts[0]?.id||'';
}
function commitQuickConfirmedDraft(d,id,draftDay){
 if(autoQuickSaving)return false;
 const type=d.direction==='income'?'income':'expense';
 const accountId=resolveAutoAccount(d);
 const categoryId=resolveAutoCategory(type,d.category);
 if(!categoryId||!accountId){
  Android.fallbackQuickDraftToReview?.(id);
  return false;
 }
 const note=String(d.note??(d.merchant?d.source+' · '+d.merchant:d.source+'支付')).trim().slice(0,120);
 const targetBook=(typeof book!=='undefined'&&book)||state.books?.[0]?.id||'daily';
 const record={id:'auto-'+id,type,amount:d.amount,date:draftDay,note,category:categoryId,account:accountId,book:targetBook,...(d.source?{autoSource:String(d.source).slice(0,40)}:{})};
 if(typeof persist==='function'&&typeof clone==='function'){
  autoQuickSaving=true;
  const next=clone();next.entries.push(record);
  persist(next).then(()=>{
   autoQuickSaving=false;
   autoDraftFinish={id,saved:true};retryAutoDraftFinish();
   toast('浮窗账单已记入本地');
   setTimeout(()=>receiveAutoDraft(),0);
  }).catch(()=>{
   autoQuickSaving=false;
   Android.fallbackQuickDraftToReview?.(id);
   toast('快速记账保存失败，已转为核对');
  });
  return true;
 }
 state.entries.push(record);
 autoDraftFinish={id,saved:true};retryAutoDraftFinish();
 toast('浮窗账单已记入本地');
 return true;
}
function openAutoTransferReview(d,id,draftDay){
 const transferId='auto-'+id;
 const options='<option value="">请选择账户</option>'+state.accounts.map(a=>`<option value="${esc(a.id)}">${esc(a.name)}</option>`).join('');
 const accounts=`<div class="formrow"><label>转出账户<select name="from" required>${options}</select></label><label>转入账户<select name="to" required>${options}</select></label></div>`;
 const amountField=field('金额（元）','amount',(d.amount/100).toFixed(2),'type="number" min="0.01" max="999999999.99" step="0.01" required');
 const dateField=field('日期','date',draftDay,'type="date" required');
 const fee=d.serviceFee>0?`<p>识别到手续费 ¥${esc(money(d.serviceFee))}</p>`:'';
 const duplicate=d.possibleDuplicate===true?'<p>2 分钟内已有同额账单，可能重复，请核对后保存。</p>':'';
 manage('核对识别转账',accounts+amountField+dateField+fee+duplicate,async f=>{
  const from=f.get('from'),to=f.get('to'),date=f.get('date');
  if(!from||!to||from===to)throw Error('请选择两个不同账户');
  if(!/^\d{4}-\d{2}-\d{2}$/.test(date))throw Error('请选择有效日期');
  if(!state.transfers?.some(transfer=>transfer.id===transferId)){
   const amount=cents(f.get('amount')),next=clone();
   (next.transfers??=[]).push({id:transferId,from,to,amount,date});
   await persist(next);
  }
  window.autoDraftSaved();
  toast('转账已记录');
 });
}
window.autoDraftEntryId=()=>autoDraftActive?.dialog===$('#entryDialog')?'auto-'+autoDraftActive.id:'';
window.autoDraftEntryMeta=()=>autoDraftActive?.dialog===$('#entryDialog')?{autoSource:autoDraftActive.source}:{};
window.autoDraftSaved=()=>{if(autoDraftActive){autoDraftAwaitingClose=autoDraftActive.dialog;finishAutoDraft(true)}};
function receiveAutoDraft(){
 if(!window.Android?.takeAutoDraft||typeof state==='undefined'||!state||document.visibilityState==='hidden'||(Android.isAppForeground&&!Android.isAppForeground()))return false;
 bindAutoDraftReview();
 if(!retryAutoDraftFinish()||autoDraftAwaitingClose||autoQuickSaving)return false;
 let opened=null;
 try{
  // Presentation acknowledgement is independent of completing or replacing the editor.
  if(autoDraftActive){if(!autoDraftActive.acknowledged)autoDraftActive.acknowledged=Android.ackAutoDraft?.(autoDraftActive.id)===true;return false}
  if(document.querySelector('dialog[open]'))return false;
  const d=JSON.parse(Android.takeAutoDraft());if(!d)return false;const id=String(d.id||d.created);
  // The database can commit just before a process dies, leaving its preference receipt pending.
  const committedId='auto-'+id;
  if(state.entries?.some(entry=>entry.id===committedId)||state.transfers?.some(transfer=>transfer.id===committedId)){
   autoDraftFinish={id,saved:true};retryAutoDraftFinish();return false;
  }
  if(!Number.isSafeInteger(d.amount)||d.amount<=0){autoDraftFinish={id,saved:false};retryAutoDraftFinish();toast('识别草稿金额无效，请手动核对');return false}
  const draftDay=draftDateString(d);
  if(d.direction==='transfer'){
   opened=$('#manageDialog');
   openAutoTransferReview(d,id,draftDay);
  }else{
   if(d.quickConfirmed===true&&!d.test&&commitQuickConfirmedDraft(d,id,draftDay))return true;
   const type=d.direction==='income'?'income':'expense';
   selectedDay=draftDay;$('#month').value=draftDay.slice(0,7);page='ledger';render();
   opened=$('#entryDialog');openEntry();
   if(typeof entryType!=='undefined')entryType=type;
   const f=$('#entryForm');f.elements.amount.value=(d.amount/100).toFixed(2);f.elements.date.value=draftDay;
   const defaultNote=d.note??(d.test?'自动记账测试（虚构金额，请勿作为真实账单保存）':(d.merchant?d.source+' · '+d.merchant:d.source+'支付（自动识别，请核对）'));
   f.elements.note.value=String(defaultNote).slice(0,120);
   const accountId=resolveAutoAccount(d);if(accountId)f.elements.account.value=accountId;
   selectedCategory=resolveAutoCategory(type,d.category)||selectedCategory;
   categoryButtons();$('#entryTitle').textContent=d.test?'测试记账窗口 · 虚构金额':'核对识别账单';
   let msg=d.test?'这是测试草稿，未写入账本。可直接取消。':(Date.now()-d.created>300000?'该草稿已等待超过 5 分钟，请核对原付款日期。':'')+'未判断类别时默认餐饮；请核对金额、分类、账户和账本，点击保存才会记账。';
   if(!d.test&&d.possibleDuplicate===true){
    msg='2 分钟内已有同额账单，可能重复；如为另一笔真实消费，可核对后保存。'+msg;
   }else if(!d.test&&state.entries?.some(entry=>String(entry.id).startsWith('auto-')&&entry.amount===d.amount&&entry.date===draftDay&&entry.autoSource===d.source)){
    msg='当天已有同来源同金额的自动账单，可能重复；如为另一笔真实消费，可核对后保存。'+msg;
   }
   $('#entryError').textContent=msg;
  }
  autoDraftActive={id,source:d.source,dialog:opened,acknowledged:false};autoDraftActive.acknowledged=Android.ackAutoDraft?.(id)===true;return true;
 }catch(e){if(opened?.open&&!autoDraftActive){autoDraftAwaitingClose=opened;opened.close()}toast(autoDraftActive?'记账窗口已打开，展示确认将自动重试':'识别草稿暂未打开，已保留，请重新进入简账');return false}
}
setInterval(()=>{receiveAutoDraft();refreshAutoBillStatus()},1000);
window.addEventListener('focus',()=>{receiveAutoDraft();refreshAutoBillStatus()});
document.addEventListener('visibilitychange',()=>{if(document.visibilityState==='visible')receiveAutoDraft()});
