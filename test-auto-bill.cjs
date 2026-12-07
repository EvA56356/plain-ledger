const fs=require('fs'),vm=require('vm'),assert=require('assert/strict');
const source=fs.readFileSync(__dirname+'/web/auto-bill.js','utf8');
const reviewHelpers=fs.readFileSync(__dirname+'/web/app.js','utf8').split('\n')
 .filter(line=>/^(?:const (?:esc|money|cents|field)=|function manage\()/.test(line)).join('\n');
const make=(id,extra={})=>({id,amount:1234,source:'支付宝',created:Date.now(),...extra});
function harness(initial=[],withPersistence=false){
 const h={drafts:initial,foreground:true,editing:false,managing:false,acknowledged:[],completed:[],finishAttempts:[],persisted:[],opened:0,failRender:false,failFill:false,failAck:false,throwAck:false,failFinish:false};
 const els={};for(const key of ['#month','#entryTitle','#entryError','#manageTitle','#manageFields','#manageError'])els[key]={value:'',textContent:'',innerHTML:''};
 const fields={};for(const key of ['amount','date','note','account'])fields[key]={value:''};els['#entryForm']={elements:fields};
 function dialog(flag){
  const listeners={};
  return {get open(){return h[flag]},addEventListener(name,fn){listeners[name]=fn},showModal(){h[flag]=true},close(){if(h[flag]){h[flag]=false;listeners.close?.()}}};
 }
 els['#entryDialog']=dialog('editing');els['#manageDialog']=dialog('managing');els['#manageForm']={};
 const android={takeAutoDraft:()=>JSON.stringify(h.drafts[0]||null),isAppForeground:()=>h.foreground,
  ackAutoDraft(id){if(h.throwAck)throw Error('native commit failed');if(h.failAck)return false;if(!h.drafts.some(d=>d.id===id))return false;h.acknowledged.push(id);return true},
  finishAutoDraft(id,saved){h.finishAttempts.push({id,saved});if(h.failFinish)return false;h.completed.push({id,saved});h.drafts=h.drafts.filter(d=>d.id!==id);return true},
  autoBillStatus:()=>JSON.stringify({enabled:true,systemEnabled:true,connected:true})};
 const context=vm.createContext({console,JSON,Date,Number,String,Android:android,window:{Android:android,addEventListener(){}},
  document:{visibilityState:'visible',querySelector:()=>h.editing?els['#entryDialog']:h.managing?els['#manageDialog']:null,addEventListener(){}},setInterval(){},
  FormData:class{constructor(form){this.values=form.values}get(name){return this.values[name]??null}},
  state:{entries:[],transfers:[],accounts:[{id:'alipay',name:'支付宝'}],categories:[{id:'child-food',name:'餐饮',type:'expense',parentId:'travel'},{id:'food',name:'餐饮',type:'expense'},{id:'other',name:'其它',type:'expense'}]},
  page:'settings',selectedDay:'',selectedCategory:'',today:()=> '2026-10-20',$:s=>els[s]||null,
  render:()=>{if(h.failRender)throw Error('render failed')},openEntry:()=>{h.opened++;h.editing=true},categoryButtons(){if(h.failFill)throw Error('fill failed')},toast(){}});
 if(withPersistence){
  context.clone=()=>JSON.parse(JSON.stringify(context.state));
  context.persist=async next=>{h.persisted.push(next);context.state=next;if(h.failAfterPersist)throw Error('render failed')};
 }
 h.run=s=>vm.runInContext(s,context);h.receive=()=>h.run('receiveAutoDraft()');h.fields=fields;h.els=els;h.close=()=>els['#entryDialog'].close();
 h.save=()=>{h.run('state.entries.push({id:window.autoDraftEntryId()});window.autoDraftSaved()');h.close()};
 h.submitTransfer=values=>{const form=els['#manageForm'];form.values=values;return form.onsubmit({target:form,preventDefault(){}})};
 h.newPage=()=>harness(h.drafts,withPersistence);
 vm.runInContext(reviewHelpers,context);
 vm.runInContext(source,context);return h;
}
{
 const h=harness([make('first')]);h.foreground=false;h.receive();assert.equal(h.opened,0);
 h.foreground=true;h.editing=true;h.receive();assert.equal(h.acknowledged.length,0);
 h.editing=false;h.failRender=true;h.receive();assert.equal(h.acknowledged.length,0);assert.equal(h.drafts[0].id,'first');
 h.failRender=false;h.receive();assert.equal(h.fields.amount.value,'12.34');assert.equal(h.fields.account.value,'alipay');assert.equal(h.run('selectedCategory'),'food');
 assert.equal(h.drafts[0].id,'first','Showing the editor must not consume a payment');
 assert.equal(h.run('window.autoDraftEntryId()'),'auto-first');h.receive();assert.equal(h.opened,1);
 const restarted=h.newPage();restarted.receive();assert.equal(restarted.fields.amount.value,'12.34','Unsaved payment survives process recreation');
 h.save();assert.deepEqual(h.completed,[{id:'first',saved:true}]);assert.equal(h.drafts.length,0);
}
{
 const h=harness([make('test',{test:true})]);h.receive();assert.match(h.els['#entryTitle'].textContent,/虚构金额/);assert.match(h.fields.note.value,/测试/);
 h.close();assert.deepEqual(h.completed,[{id:'test',saved:false}]);
}
{
 const h=harness([make('waiting',{created:Date.now()-360000})]);h.receive();assert.match(h.els['#entryError'].textContent,/超过 5 分钟/);assert.equal(h.drafts.length,1);
 h.close();assert.equal(h.drafts.length,0);
}
{
 const h=harness([make('queue-first'),make('queue-second',{amount:990})]);h.receive();h.fields.amount.value='77.77';h.receive();
 assert.equal(h.fields.amount.value,'77.77','A second payment cannot overwrite an existing edit');assert.equal(h.opened,1);
 h.save();h.receive();assert.equal(h.fields.amount.value,'9.90');assert.equal(h.drafts[0].id,'queue-second');
 h.close();assert.deepEqual(h.completed,[{id:'queue-first',saved:true},{id:'queue-second',saved:false}]);
}
for(const failure of ['failAck','throwAck']){
 const h=harness([make(failure)]);h[failure]=true;h.receive();const before=h.opened;assert.equal(h.editing,true);assert.equal(h.drafts.length,1);
 h.fields.amount.value='44.44';h.receive();h[failure]=false;h.receive();assert.equal(h.opened,before);assert.equal(h.fields.amount.value,'44.44');assert.equal(h.drafts.length,1);
 h.close();assert.equal(h.drafts.length,0,'Explicit cancel completes even if initial display receipt failed');
}
{
 const h=harness([make('save-receipt'),make('next',{amount:765})]);h.receive();h.failFinish=true;h.save();
 h.receive();assert.equal(h.opened,1);assert.equal(h.drafts.length,2,'A completion failure preserves the head and blocks replacement');
 h.failFinish=false;h.receive();assert.equal(h.fields.amount.value,'7.65');assert.equal(h.drafts[0].id,'next');
}
{
 const h=harness([make('committed-before-crash')]);h.run("state.entries.push({id:'auto-committed-before-crash'})");h.receive();
 assert.equal(h.opened,0,'An already committed stable entry must not open or append again');assert.deepEqual(h.completed,[{id:'committed-before-crash',saved:true}]);
}
{
 const h=harness([make('fill-retry')]);h.failFill=true;h.receive();assert.equal(h.editing,false);assert.equal(h.drafts.length,1);assert.equal(h.completed.length,0);
 h.failFill=false;h.receive();assert.equal(h.editing,true);assert.equal(h.drafts.length,1);
}
{
 const created=new Date(2026,9,20,12).getTime(),h=harness([make('another-real-payment',{created})]);
 h.run("state.entries.push({id:'auto-earlier-payment',autoSource:'支付宝',amount:1234,date:'2026-10-20'})");h.receive();
 assert.match(h.els['#entryError'].textContent,/可能重复/);assert.equal(h.run('window.autoDraftEntryMeta().autoSource'),'支付宝');
 h.save();assert.equal(h.drafts.length,0,'A duplicate warning must still allow a distinct real payment to be saved');
}
{
 const created=new Date(2026,9,20,12).getTime(),h=harness([make('different-source-or-date',{created})]);
 h.run("state.entries.push({id:'auto-other-source',autoSource:'微信',amount:1234,date:'2026-10-20'},{id:'auto-other-date',autoSource:'支付宝',amount:1234,date:'2026-10-19'})");h.receive();
 assert.doesNotMatch(h.els['#entryError'].textContent,/可能重复/);assert.equal(h.drafts.length,1);
}
{
 const h=harness([make('original-date',{created:new Date(2026,9,19,23,59).getTime()})]);h.receive();assert.equal(h.fields.date.value,'2026-10-19');assert.equal(h.els['#month'].value,'2026-10');
 assert.match(h.run('autoBillStatusText({enabled:false,systemEnabled:true,connected:true})'),/应用内识别已暂停/);
 assert.match(h.run('autoBillStatusText({enabled:true,systemEnabled:true,connected:false})'),/服务未连接/);
}
{
 const h=harness([make('with-merchant',{source:'微信',merchant:'瑞幸咖啡',possibleDuplicate:true,direction:'expense'})]);
 h.receive();
 assert.equal(h.fields.note.value,'微信 · 瑞幸咖啡');
 assert.match(h.els['#entryError'].textContent,/2 分钟内已有同额账单/);
 h.save();
 assert.equal(h.drafts.length,0);
}
{
 const h=harness([make('quick-1',{source:'支付宝',amount:2850,merchant:'示例便利店',note:'支付宝 · 示例便利店',category:'餐饮',direction:'expense',quickConfirmed:true})]);
 h.receive();
 assert.equal(h.opened,0,'Quick-confirmed draft commits silently without opening entry dialog');
 assert.deepEqual(h.completed,[{id:'quick-1',saved:true}]);
 assert.equal(h.run('state.entries.length'),1);
 assert.equal(h.run('state.entries[0].id'),'auto-quick-1');
 assert.equal(h.run('state.entries[0].amount'),2850);
 assert.equal(h.run('state.entries[0].category'),'food');
}
{
 const h=harness([make('quick-dup',{source:'支付宝',amount:2850,quickConfirmed:true})]);
 h.run("state.entries.push({id:'auto-quick-dup',amount:2850})");
 h.receive();
 assert.equal(h.opened,0);
 assert.equal(h.run('state.entries.length'),1,'Already committed quick-confirmed draft stays idempotent');
 assert.deepEqual(h.completed,[{id:'quick-dup',saved:true}]);
}
{
 const h=harness([make('quick-missing-cat',{source:'支付宝',amount:1800,direction:'income',quickConfirmed:true})]);
 h.run("Android.fallbackQuickDraftToReview=(id)=>{}");
 h.receive();
 assert.equal(h.opened,1,'Quick draft without matching category falls back to review dialog');
}
{
 const h=harness([]);
 assert.doesNotThrow(()=>h.run('autoBillSettings()'));
 assert.match(h.run('autoBillRomHtml({romPermissions:{isMiuiOrHyperOs:true,romName:"HyperOS",bgPopupAllowed:"denied",batteryOptimizationIgnored:false,notificationsEnabled:true,urgentChannelHeadsUpReady:true}})'),/小米 \/ HyperOS 专属权限自检/);
}
for(const quickConfirmed of [false,true]){
 const bankPayment={source:'微信',payMethod:'微信支付 · 招商银行储蓄卡',merchant:'示例商户',note:'',quickConfirmed};
 const h=harness([make('bank-method',bankPayment),make('chosen-account',{...bankPayment,account:'cash'})]);
 h.run("state.accounts.push({id:'wechat',name:'微信'},{id:'bank',name:'银行卡'},{id:'cash',name:'现金'})");
 h.receive();
 assert.equal(quickConfirmed?h.run('state.entries[0].account'):h.fields.account.value,'bank');
 assert.equal(quickConfirmed?h.run('state.entries[0].note'):h.fields.note.value,'','An explicitly empty note survives the merchant fallback');
 if(!quickConfirmed)h.close();
 h.receive();
 assert.equal(quickConfirmed?h.run('state.entries[1].account'):h.fields.account.value,'cash','The selected account has priority over payment method and source');
}
{
 const h=harness();
 const rom=permissions=>h.run(`autoBillRomHtml({romPermissions:${JSON.stringify(permissions)}})`);
 const miui={isMiuiOrHyperOs:true,romName:'HyperOS',notificationsEnabled:true,urgentChannelHeadsUpReady:false};
 const notCreated=rom({...miui,batteryOptimizationIgnored:true,urgentChannelState:'not_created'});
 assert.match(notCreated,/已忽略系统电池优化.*小米省电策略中确认已设为“无限制”/);
 assert.match(notCreated,/重要提醒渠道尚未创建/);
 assert.doesNotMatch(notCreated,/渠道被降级/);
 const legacy=rom({...miui,batteryOptimizationIgnored:false});
 assert.match(legacy,/仍受系统电池优化.*小米省电策略中确认已设为“无限制”/);
 assert.match(legacy,/重要提醒渠道被降级/);
 assert.match(rom({...miui,urgentChannelState:'ready'}),/渠道重要性已就绪/);
 assert.match(rom({...miui,urgentChannelState:'disabled'}),/重要提醒渠道已关闭/);
}
async function testTransferReview(){
 const occurredAt=new Date(2026,9,19,23,59).getTime();
 const h=harness([make('withdrawal',{direction:'transfer',occurredAt,serviceFee:50,possibleDuplicate:true}),make('next')],true);
 h.run("state.accounts.push({id:'bank',name:'银行卡'});delete state.transfers");
 assert.equal(h.receive(),true);
 assert.equal(h.els['#manageDialog'].open,true);
 assert.equal(h.els['#entryDialog'].open,false);
 assert.equal(h.els['#manageTitle'].textContent,'核对识别转账');
 const fields=h.els['#manageFields'].innerHTML;
 assert.match(fields,/转出账户<select name="from"/);assert.match(fields,/转入账户<select name="to"/);
 assert.match(fields,/name="amount" value="12\.34"/);assert.match(fields,/name="date" value="2026-10-19"/);
 assert.match(fields,/手续费 ¥0\.50/);assert.match(fields,/可能重复/);
 assert.deepEqual(h.acknowledged,['withdrawal']);
 assert.equal(h.receive(),false,'The pending expense waits for the transfer dialog');
 assert.equal(h.run('window.autoDraftEntryId()'),'');
 const edited={from:'alipay',to:'bank',amount:'12.50',date:'2026-10-18'};
 await h.submitTransfer({...edited,to:'alipay'});
 assert.match(h.els['#manageError'].textContent,/请选择两个不同账户/);
 assert.equal(h.persisted.length,0);
 h.failAfterPersist=true;
 await h.submitTransfer(edited);
 assert.equal(h.els['#manageDialog'].open,true);
 assert.deepEqual(h.finishAttempts,[]);
 h.failAfterPersist=false;
 h.failFinish=true;
 await h.submitTransfer(edited);
 assert.equal(h.els['#manageDialog'].open,false);
 assert.equal(h.persisted.length,1,'Retrying the form after a committed save does not append the same transfer');
 assert.equal(h.run('state.entries.length'),0);
 const saved={id:'auto-withdrawal',from:'alipay',to:'bank',amount:1250,date:'2026-10-18'};
 assert.deepEqual(JSON.parse(h.run('JSON.stringify(state.transfers)')),[saved]);
 assert.deepEqual(h.finishAttempts,[{id:'withdrawal',saved:true}]);
 assert.deepEqual(h.completed,[]);
 assert.equal(h.drafts[0].id,'withdrawal','The committed draft can remain queued if the completion receipt fails');
 const restarted=h.newPage();
 restarted.run(`state.transfers=${JSON.stringify([saved])}`);
 assert.equal(restarted.receive(),false);
 assert.equal(restarted.els['#manageDialog'].open,false);
 assert.deepEqual(restarted.completed,[{id:'withdrawal',saved:true}]);
 assert.equal(restarted.run('state.transfers.length'),1);
 assert.equal(restarted.receive(),true);
 assert.equal(restarted.els['#entryDialog'].open,true);

 const cancelled=harness([make('cancel-transfer',{direction:'transfer'}),make('after-cancel')]);
 cancelled.receive();
 assert.equal(cancelled.els['#manageDialog'].open,true);
 cancelled.els['#manageDialog'].close();
 assert.deepEqual(cancelled.completed,[{id:'cancel-transfer',saved:false}]);
 assert.equal(cancelled.receive(),true);
 assert.equal(cancelled.els['#entryDialog'].open,true);
}
testTransferReview().then(()=>console.log('Automatic draft delivery, transfer review and recovery, ordered queue, account selection, empty notes and diagnostics checks passed'))
 .catch(error=>{console.error(error);process.exitCode=1});
