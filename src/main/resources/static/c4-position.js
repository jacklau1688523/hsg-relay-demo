'use strict';
const $ = id => document.getElementById(id);
const esc = value => String(value ?? '—').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const money = value => value == null ? '—' : Number(value).toLocaleString('en-US',{maximumFractionDigits:2});
const state = {snapshots:[], holds:[], legacy:[], providers:[], revision:0, currencies:[]};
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
function renderRows() {
  const provider=$('balanceFilterProvider').value,currency=$('balanceFilterCurrency').value;
  const rows=state.snapshots.filter(s=>(!provider||s.providerCode===provider)&&(!currency||s.currency===currency));
  $('balanceRowCount').textContent=`Nostro 头寸快照（${rows.length} 行）`;
  $('balanceRevision').textContent=`路由配置版本 ${state.revision}`;
  $('balanceRows').innerHTML=rows.map(s=>{
    const reserve=Number(state.legacy.find(b=>b.provider===s.providerCode&&b.currency===s.currency)?.reserved||0);
    const active=Number(state.holds.find(h=>h.providerCode===s.providerCode&&h.nostroAccountId===s.nostroAccountId&&h.currency===s.currency)?.activeAmount||0);
    const ambiguous=reserve>0&&state.snapshots.filter(row=>row.providerCode===s.providerCode&&row.currency===s.currency).length>1;
    const available=ambiguous?null:String(s.balanceType)==='AVAILABLE'?Number(s.accountBalance)-active:Number(s.accountBalance)-reserve-active;
    const age=s.balanceAsOf?Math.max(0,Math.floor((Date.now()-Date.parse(s.balanceAsOf))/1000)):null;
    return `<tr><td><b>${esc(s.providerCode)}</b><br>${esc(s.nostroAccountId)}</td><td>${esc(s.currency)}</td><td>${esc(money(s.accountBalance))}<br><small>${esc(s.balanceType)}</small></td><td>${esc(money(reserve+active))}</td><td>${ambiguous?'账户占用待分配':esc(money(available))}</td><td>${esc(s.balanceAsOf)}<br><small>数据年龄 ${age==null?'—':age+' 秒'}</small></td><td>${esc(s.syncStatus)}<br><small>${esc(s.sourceMode)} · ${esc(s.sourceReference)}</small></td><td>${esc(s.syncedAt)}</td><td><button type="button" class="btn secondary tiny" data-sync="${esc(s.providerCode)}">立即同步</button> <a href="/provider-detail.html?code=${encodeURIComponent(s.providerCode)}&tab=balances">配置 ↗</a></td></tr>`;
  }).join('')||'<tr><td colspan="9">暂无头寸快照。</td></tr>';
}
async function refresh() {
  const [listing,snapshots,holds]=await Promise.all([api('/c4/balances'),api('/nostro/snapshots'),api('/nostro/holds')]);
  state.snapshots=snapshots;state.holds=holds;state.legacy=listing.rows.map(r=>r.balance);state.providers=listing.fundingSwitches;
  state.revision=listing.revision;state.currencies=[...listing.currencies].sort();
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
