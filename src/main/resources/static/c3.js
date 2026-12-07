'use strict';
const $=id=>document.getElementById(id);
const esc=v=>String(v??'—').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const state={revision:0,rows:[],currencies:[],countries:[],providers:[],editing:null};
const active=r=>r.enabled!==false;
async function api(path,options={}){const r=await fetch('/api'+path,{...options,headers:{'Content-Type':'application/json'}});const data=await r.json();if(!r.ok)throw Error(data.error||data.message||`HTTP ${r.status}`);return data;}
function options(values,selected){return values.map(v=>`<option value="${esc(v)}" ${v===selected?'selected':''}>${esc(v)}</option>`).join('');}
// 覆盖行币种下拉：ALL（不限交易币种）在首位，其后是有汇率的具体币种；编辑时当前行的币种即使在清单之外也保留为可选项
function currencyList(selected){return ['ALL',...[...new Set([...state.currencies,selected])].filter(c=>c&&c!=='ALL').sort()];}
const currencyLabel=c=>c==='ALL'?'ALL · 不限币种':c;
// 受益行国家下拉：ALL + ISO 3166-1（与 C2 监管规则、Check 页同一份清单）；清单未取到或当前值不在清单里时，仍保留 ALL 和当前值
function countryOptions(selected){
    const list=(state.countries.length?state.countries:[{code:'ALL',name:'全部国家'}]).slice();
    if(selected&&!list.some(c=>c.code===selected))list.push({code:selected,name:''});
    return list.map(c=>`<option value="${esc(c.code)}"${c.code===selected?' selected':''}>${c.name?`${esc(c.code)} · ${esc(c.name)}`:esc(c.code)}</option>`).join('');
}
function apply(data){state.rows=data.rows;state.revision=data.revision;state.currencies=[...data.currencies];$('revision').textContent=`配置版本 ${state.revision}`;render();}
function render(){const rows=state.rows.filter(({reach:r})=>(!$('filterProvider').value||r.provider===$('filterProvider').value)&&(!$('filterCurrency').value||r.currency===$('filterCurrency').value)&&(!$('filterCountry').value.trim()||r.country===$('filterCountry').value.trim().toUpperCase())&&(!$('filterStatus').value||String(active(r))===$('filterStatus').value));$('rowCount').textContent=`业务覆盖列表（共 ${rows.length} 条）`;$('rows').innerHTML=rows.map(({index,reach:r})=>`<tr><td>#${index+1}<br>${esc(r.provider)}</td><td>${esc(r.currency)}</td><td>${esc(r.country)}<br>${esc(r.region)}</td><td class="banklist">${r.bics.length?'LIST<br>'+esc(r.bics.join(', ')):'ALL'}</td><td>${esc(r.charges.join(' / '))}</td><td><span class="badge ${active(r)?'pass':'pending'}">${active(r)?'启用':'停用'}</span></td><td><button type="button" class="btn secondary tiny" data-edit="${index}">编辑</button> <button type="button" class="btn secondary tiny" data-toggle="${index}">${active(r)?'停用':'启用'}</button> <button type="button" class="btn secondary tiny" data-delete="${index}">删除</button></td></tr>`).join('')||'<tr><td colspan="7">暂无符合条件的覆盖行</td></tr>';}
async function reload(){apply(await api('/c3/reaches'));$('pageError').textContent='';}
$('query').onclick=render;
for(const id of ['filterProvider','filterCurrency','filterStatus'])$(id).onchange=render;
$('refresh').onclick=()=>reload().catch(e=>$('pageError').textContent=e.message);
function closeReach(){ $('reachModal').classList.remove('show');state.editing=null;$('newReach').focus(); }
function openReach(entry=null){
    state.editing=entry;
    const r=entry?.reach||{provider:$('filterProvider').value||state.providers[0]?.code||'',currency:'USD',country:'ALL',region:'ALL',bics:[],charges:['OUR','SHA','BEN'],zone:'Asia/Hong_Kong',cutoff:'17:00',offsetDays:0,perPaymentUsd:2000000,dailyUsd:10000000,holidays:[],annualHolidays:[],enabled:true};
    $('reachModalTitle').textContent=entry?`编辑覆盖行 #${entry.index+1}`:'新增业务覆盖';
    $('reachForm').innerHTML=`<div class="layout3"><div class="field"><label>合作方 *</label><select name="provider" required>${state.providers.map(p=>`<option value="${esc(p.code)}"${p.code===r.provider?' selected':''}>${esc(p.code)} · ${esc(p.name)}</option>`).join('')}</select></div><div class="field"><label>交易币种 *</label><select name="currency" required>${currencyList(r.currency).map(c=>`<option value="${esc(c)}"${c===r.currency?' selected':''}>${esc(currencyLabel(c))}</option>`).join('')}</select></div><div class="field"><label>受益行国家 *</label><select name="country" required>${countryOptions(r.country)}</select></div><div class="field"><label>受益人地区 *</label><input name="region" value="${esc(r.region)}" maxlength="6" required></div><div class="field"><label>银行范围 *</label><select name="bankScope"><option value="ALL"${r.bics.length?'':' selected'}>ALL · 全部银行</option><option value="LIST"${r.bics.length?' selected':''}>LIST · 指定 BIC8</option></select></div><div class="field"><label>状态</label><select name="enabled"><option value="true"${active(r)?' selected':''}>启用</option><option value="false"${active(r)?'':' selected'}>停用</option></select></div></div><div class="field" id="reachBics" style="margin-top:12px"><label>BIC8 列表（逗号或换行分隔）</label><textarea name="bics" placeholder="ICBKCNBJ, BKCHCNBJ">${esc(r.bics.join(', '))}</textarea></div><div class="field" style="margin-top:12px"><label>支持的扣费方式 *</label><div class="checks">${['OUR','SHA','BEN'].map(c=>`<label><input type="checkbox" name="charges" value="${c}"${r.charges.includes(c)?' checked':''}>${c}</label>`).join('')}</div></div><div class="notice">该覆盖行同时承载 C5 截单日历；编辑会保留这些参数，删除会一并删除。修改合作方会把本行及其 C5 参数移至所选合作方。交易限额已在 C6 页面按条件规则独立配置，与覆盖行无关。</div><div class="err" id="reachFormError" role="alert"></div><div class="actions" style="margin-top:14px"><button type="submit" class="btn" id="saveReach">保存业务覆盖</button><button type="button" class="btn secondary" id="cancelReach">取消</button></div>`;
    $('reachBics').classList.toggle('hidden',!r.bics.length);
    $('reachModal').classList.add('show');
}
$('newReach').onclick=()=>openReach();
$('closeReach').onclick=closeReach;
$('reachModal').addEventListener('click',e=>{if(e.target===$('reachModal')||e.target.id==='cancelReach')closeReach();});
document.addEventListener('keydown',e=>{if(e.key==='Escape'&&$('reachModal').classList.contains('show'))closeReach();});
$('reachForm').addEventListener('change',e=>{
    if(e.target.name==='bankScope')$('reachBics').classList.toggle('hidden',e.target.value!=='LIST');
    // 国家改了以后，已填的地区若不属于新国家（或国家改为 ALL），自动回到 ALL，避免提交时才报「地区须属于所选国家」
    if(e.target.name==='country'){const region=e.target.form.elements.region;if(region&&region.value!=='ALL'&&(e.target.value==='ALL'||!region.value.trim().toUpperCase().startsWith(e.target.value+'-')))region.value='ALL';}
});
$('reachForm').addEventListener('submit',async e=>{
    e.preventDefault();
    const form=e.target,values=Object.fromEntries(new FormData(form).entries()),error=$('reachFormError'),previous=state.editing;
    const provider=form.elements.provider.value,country=values.country.trim().toUpperCase(),region=values.region.trim().toUpperCase();
    const charges=[...form.querySelectorAll('[name="charges"]:checked')].map(x=>x.value);
    const bics=values.bankScope==='LIST'?values.bics.toUpperCase().split(/[,\s]+/).filter(Boolean):[];
    error.textContent='';
    if(!provider||!values.currency||!/^(ALL|[A-Z]{2})$/.test(country)||!/^(ALL|[A-Z]{2}-[A-Z0-9]{1,3})$/.test(region)){error.textContent='请填写合作方、币种及有效的国家/地区代码';return;}
    if(country==='ALL'&&region!=='ALL'||country!=='ALL'&&region!=='ALL'&&!region.startsWith(country+'-')){error.textContent='受益人地区须属于所选国家；国家为 ALL 时地区也应为 ALL';return;}
    if(!charges.length){error.textContent='至少选择一种扣费方式';return;}
    if(values.bankScope==='LIST'&&(!bics.length||bics.some(b=>!/^[A-Z0-9]{8}$/.test(b)))){error.textContent='LIST 范围至少填写一个合法的 BIC8';return;}
    const reach={...(previous?.reach||{zone:'Asia/Hong_Kong',cutoff:'17:00',offsetDays:0,perPaymentUsd:2000000,dailyUsd:10000000,holidays:[],annualHolidays:[]}),provider,currency:values.currency,country,region,bics,charges,enabled:values.enabled==='true'};
    $('saveReach').disabled=true;
    try{await api('/c3/reaches',{method:'POST',body:JSON.stringify({revision:state.revision,index:previous?.index??null,bankScope:values.bankScope,reach})});closeReach();await reload();$('listNote').textContent=`${provider} 的业务覆盖已保存。`;}
    catch(failure){error.textContent=failure.message;$('saveReach').disabled=false;}
});
$('rows').addEventListener('click',async e=>{
    const button=e.target.closest('[data-edit],[data-toggle],[data-delete]');if(!button)return;
    const index=Number(button.dataset.edit??button.dataset.toggle??button.dataset.delete),entry=state.rows.find(x=>x.index===index);
    if(!entry)return;
    if(button.hasAttribute('data-edit')){openReach(entry);return;}
    const deleting=button.hasAttribute('data-delete');
    if(!confirm(deleting?`确定删除 ${entry.reach.provider} 的覆盖行 #${index+1}？对应 C5 截单日历也会一并删除（交易限额规则在 C6 页面独立维护，不受影响）`:`确定${active(entry.reach)?'停用':'启用'}覆盖行 #${index+1}？`))return;
    button.disabled=true;
    try{await api(`/c3/reaches/${index}/${deleting?'delete':'toggle'}`,{method:'POST',body:JSON.stringify({revision:state.revision})});await reload();$('listNote').textContent=`覆盖行 #${index+1} 已${deleting?'删除':active(entry.reach)?'停用':'启用'}。`;}
    catch(failure){$('pageError').textContent=failure.message;button.disabled=false;}
});
$('simForm').onsubmit=async e=>{e.preventDefault();$('simulate').disabled=true;try{const req={providerCode:$('simProvider').value,paymentCurrency:$('simCurrency').value,beneficiaryBankCountry:$('simCountry').value.trim().toUpperCase(),beneficiaryRegion:$('simRegion').value.trim().toUpperCase()||null,beneficiaryBankBic:$('simBic').value.trim().toUpperCase(),chargeOption:$('simCharge').value};const r=await api('/c3/simulate',{method:'POST',body:JSON.stringify(req)});if(r.reasonCode==='SKIPPED'){$('simResult').className='';$('simResult').innerHTML='<div class="result">↷ C3 已跳过</div><div class="notice">C3 校验开关已关闭，不执行覆盖可达性过滤。</div>';return;}const fieldNames={currency:'币种',country:'国家',region:'地区',bankScope:'银行范围',chargeOption:'扣费方式'};$('simResult').className='';$('simResult').innerHTML=`<div class="result ${r.passed?'':'error'}">${r.passed?'C3 PASS · 覆盖可达':'C3 FAIL · NO_REACH'}</div><div class="notice">${r.passed?`命中最精确覆盖行 #${r.selectedIndex+1}。C5/C6 使用此行的参数：截单 ${esc(r.selectedReach.cutoff)} ${esc(r.selectedReach.zone)}，偏移 ${r.selectedReach.offsetDays} 工作日，单笔上限 USD ${esc(r.selectedReach.perPaymentUsd)}，每日上限 USD ${esc(r.selectedReach.dailyUsd)}。` : r.coverageMatched ? '有覆盖行满足基础五项条件，但未满足字段库附加条件。' : '没有任何启用覆盖行同时满足全部五项条件。'}<br>配置版本 ${r.revision}</div>${r.rows.map(row=>`<div class="matchrow ${row.index===r.selectedIndex?'selected':''}"><b>#${row.index+1} ${row.index===r.selectedIndex?'· 已选中':row.matched?'· 匹配':active(row.reach)?'· 未匹配':'· 已停用'}</b><div class="muted">${esc(row.reach.currency)} / ${esc(row.reach.country)} / ${esc(row.reach.region)} / ${row.reach.bics.length?'LIST':'ALL'}</div><div class="criteria">${row.criteria.map(c=>`<div class="${c.passed?'good':'err'}">${c.passed?'✓':'✕'} ${fieldNames[c.field]}<br>配置 ${esc(c.expected)}<br>交易 ${esc(c.actual||'未提供')}</div>`).join('')}</div></div>`).join('')||'<p class="muted">此合作方暂无覆盖行。</p>'}`;}catch(e){$('simResult').className='err';$('simResult').textContent=e.message;}finally{$('simulate').disabled=false;}};
(async()=>{try{const [providers,data,countries]=await Promise.all([api('/providers'),api('/c3/reaches'),api('/c2/regulatory-rules/options').then(o=>o.countries||[],()=>[])]);state.providers=providers;state.countries=countries;for(const id of ['simProvider'])$(id).innerHTML=providers.map(p=>`<option value="${esc(p.code)}">${esc(p.code)} · ${esc(p.name)}</option>`).join('');$('filterProvider').innerHTML='<option value="">全部合作方</option>'+options(providers.map(p=>p.code));for(const id of ['simCurrency'])$(id).innerHTML=options(data.currencies,'USD');$('filterCurrency').innerHTML='<option value="">全部币种</option><option value="ALL">ALL · 不限币种</option>'+options(data.currencies);$('simProvider').value='PROV-GD';const requested=new URLSearchParams(location.search);if(requested.get('provider')&&providers.some(p=>p.code===requested.get('provider')))$('filterProvider').value=requested.get('provider');apply(data);if(requested.get('new')==='1')openReach();}catch(e){$('pageError').textContent=e.message;}})();
