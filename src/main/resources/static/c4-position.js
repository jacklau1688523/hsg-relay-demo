'use strict';
const $ = id => document.getElementById(id);
const esc = value => String(value ?? '—').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const money = value => value == null ? '—' : Number(value).toLocaleString('en-US',{maximumFractionDigits:2});
const exact = value => value == null ? '—' : Number(value).toLocaleString('en-US',{maximumFractionDigits:6});
const when = value => { const d=new Date(value); return value==null||isNaN(d)?String(value??'—'):d.toLocaleString('zh-CN',{hour12:false}); };
const state = {snapshots:[], holds:[], legacy:[], providers:[], configs:{}, revision:0, currencies:[]};
async function api(path,options={}) {
  const response=await fetch('/api'+path,{...options,headers:{'Content-Type':'application/json'}});
  const body=await response.json();
  if(!response.ok) throw Error(body.error||body.message||response.statusText);
  return body;
}
function options(select,values) {
  const old=select.value;
  select.innerHTML='<option value="">全部</option>'+values.map(v=>`<option value="${esc(v)}">${esc(v)}</option>`).join('');
  select.value=values.includes(old)?old:'';
}
// 可用头寸与 C4 判定（NostroPositionService）同一口径：AVAILABLE 余额只扣尚未反映到银行头寸的本地占用，BOOKED 余额再扣配置里的未记账占用；
// 同币种多个账户且存在未记账占用时无法分摊到账户（C4 拒绝），显示「账户占用待分配」。
// 表格只展示可用头寸；口径、余额、占用、银行余额时间、来源、最近同步放进悬停提示，仅在快照过期 / 同步失败等异常时于数字下方加一行提示。
function availableOf(snapshot,now) {
  const legacy=state.legacy.find(b=>b.provider===snapshot.providerCode&&b.currency===snapshot.currency);
  const reserve=Number(legacy?.reserved||0);
  const active=Number(state.holds.find(h=>h.providerCode===snapshot.providerCode&&h.nostroAccountId===snapshot.nostroAccountId&&h.currency===snapshot.currency)?.activeAmount||0);
  const ambiguous=reserve>0&&state.snapshots.filter(row=>row.providerCode===snapshot.providerCode&&row.currency===snapshot.currency).length>1;
  const age=snapshot.balanceAsOf?Math.floor((now-Date.parse(snapshot.balanceAsOf))/1000):NaN;
  // 与 C4 一致：口径须为 BOOKED / AVAILABLE、余额与占用非负、银行余额时间有效（存在且不在未来）
  const valid=['BOOKED','AVAILABLE'].includes(String(snapshot.balanceType))&&snapshot.accountBalance!=null&&Number(snapshot.accountBalance)>=0&&reserve>=0&&age>=0;
  const value=ambiguous||!valid?null:String(snapshot.balanceType)==='AVAILABLE'?Number(snapshot.accountBalance)-active:Number(snapshot.accountBalance)-reserve-active;
  const maxAge=state.configs[snapshot.providerCode]?.maxSnapshotAgeSeconds??180;
  const warning=ambiguous?'账户占用待分配':!valid?'余额或占用数据无效':age>maxAge?`快照已过期（数据年龄 ${age} 秒，上限 ${maxAge} 秒）`
    :state.configs[snapshot.providerCode]?.lastSyncStatus==='ERROR'?'最近一次同步失败':'';
  const detail=[`可用头寸 ${value==null?'—':exact(value)} ${snapshot.currency}`,`账户余额 ${exact(snapshot.accountBalance)}（${snapshot.balanceType??'—'}）`,
    `未记账占用 ${exact(reserve+active)}`,`银行余额时间 ${when(snapshot.balanceAsOf)}（数据年龄 ${age>=0?age:'—'} 秒）`,
    `同步状态 ${snapshot.syncStatus??'—'} · 来源 ${snapshot.sourceMode??'—'} · ${snapshot.sourceReference??'—'}`,`最近同步 ${when(snapshot.syncedAt)}`].join('\n');
  return {value,warning,detail};
}
function renderRows() {
  const provider=$('balanceFilterProvider').value,currency=$('balanceFilterCurrency').value;
  const rows=state.snapshots.filter(s=>(!provider||s.providerCode===provider)&&(!currency||s.currency===currency));
  const now=Date.now();
  $('balanceRowCount').textContent=`Nostro 可用头寸（${rows.length} 行）`;
  $('balanceRevision').textContent=`路由配置版本 ${state.revision}`;
  $('balanceRows').innerHTML=rows.map(s=>{
    const {value,warning,detail}=availableOf(s,now);
    const amount=value==null?warning:money(value);
    return `<tr><td><b>${esc(s.providerCode)}</b><br>${esc(s.nostroAccountId)}</td><td>${esc(s.currency)}</td><td class="${value!=null&&value<0?'neg':''}" title="${esc(detail)}">${esc(amount)}${value!=null&&warning?`<br><small class="bad">${esc(warning)}</small>`:''}</td><td><button type="button" class="btn secondary tiny" data-sync="${esc(s.providerCode)}">立即同步</button> <a href="/provider-detail.html?code=${encodeURIComponent(s.providerCode)}&tab=balances">配置 ↗</a></td></tr>`;
  }).join('')||'<tr><td colspan="4">暂无头寸快照。</td></tr>';
}
async function refresh() {
  const [listing,snapshots,holds]=await Promise.all([api('/c4/balances'),api('/nostro/snapshots'),api('/nostro/holds')]);
  state.snapshots=snapshots;state.holds=holds;state.legacy=listing.rows.map(r=>r.balance);state.providers=listing.fundingSwitches;
  state.revision=listing.revision;state.currencies=[...listing.currencies].sort();
  // 各合作方的同步配置只用于判断快照是否已过期、最近一次同步是否失败（上限与 C4 判定一致）；取不到时按默认上限 180 秒
  const configs=await Promise.all([...new Set(snapshots.map(s=>s.providerCode))].map(async code=>[code,await api(`/nostro/${encodeURIComponent(code)}`).then(d=>d.config,()=>null)]));
  state.configs=Object.fromEntries(configs.map(([code,config])=>[code,config]));
  options($('balanceFilterProvider'),[...new Set([...snapshots.map(s=>s.providerCode),...state.providers.map(p=>p.code)])].sort());
  options($('balanceFilterCurrency'),[...new Set(snapshots.map(s=>s.currency))].sort());
  $('simProvider').innerHTML=state.providers.map(p=>`<option value="${esc(p.code)}">${esc(p.code)} · ${esc(p.name)}</option>`).join('');
  for (const id of ['simDebit','simPayment']) $(id).innerHTML=state.currencies.map(c=>`<option value="${esc(c)}">${esc(c)}</option>`).join('');
  renderRows(); updateSwitch();
}
function updateSwitch() {
  const provider=state.providers.find(p=>p.code===$('simProvider').value);
  $('simSwitch').options[0].textContent=`使用合作方开关（当前 ${provider?.fundingCheckEnabled?'ON':'OFF'}）`;
}
$('balanceFilterProvider').onchange=renderRows;
$('balanceFilterCurrency').onchange=renderRows;
$('balanceQuery').onclick=renderRows;
$('balanceRefresh').onclick=async()=>{try{await refresh();$('pageError').textContent='';}catch(e){$('pageError').textContent=e.message;}};
$('simProvider').onchange=updateSwitch;
$('balanceRows').onclick=async event=>{
  const code=event.target.closest('[data-sync]')?.dataset.sync;if(!code)return;
  try {const result=await api(`/nostro/${encodeURIComponent(code)}/sync`,{method:'POST'});await refresh();$('pageError').textContent=result.status==='SUCCESS'?'同步完成：'+result.rowCount+' 行':result.error;}
  catch(e){$('pageError').textContent=e.message;}
};
$('simForm').onsubmit=async event=>{
  event.preventDefault();$('simulate').disabled=true;
  try {
    const input={providerCode:$('simProvider').value,nostroAccountId:$('simAccount').value||null,
      debitCurrency:$('simDebit').value,paymentCurrency:$('simPayment').value,
      amount:$('simAmount').value,requiredNostroAmount:$('simRequired').value||null,
      fundingCheckEnabled:$('simSwitch').value===''?null:$('simSwitch').value==='true'};
    const result=await api('/c4/simulate',{method:'POST',body:JSON.stringify(input)});
    const d=result.decision,p=d.position;
    $('simResult').className=d.status==='PASS'||d.status==='SKIPPED'?'':'err';
    $('simResult').innerHTML=`<h2>C4 ${esc(d.status)}</h2><p>${esc(d.reasonCode||d.message)}</p>`+
      (p?`<div class="step">合作方 ${esc(p.providerCode)} · 账户 ${esc(p.accountId)} · ${esc(p.currency)}</div>
      <div class="step">余额 ${esc(money(p.accountBalance))}（${esc(p.balanceType)}） · 未记账占用 ${esc(money(p.pendingReserved))}</div>
      <div class="step">可用头寸 ${esc(money(p.availableBalance))} ≥ 本笔所需 ${esc(money(p.requiredAmount))}</div>
      <div class="step">银行余额时间 ${esc(p.balanceAsOf)} · 年龄 ${esc(p.snapshotAgeSeconds)} 秒 · ${esc(p.snapshotStatus)}</div>
      <div class="step">来源 ${esc(p.sourceMode)} / ${esc(p.sourceReference)} · 快照 #${esc(p.snapshotId)}</div>`:'')+
      `<p>${esc(result.note)}</p>`;
  } catch(e){$('simResult').className='err';$('simResult').textContent=e.message;}
  finally{$('simulate').disabled=false;}
};
refresh().catch(e=>$('pageError').textContent=e.message);
