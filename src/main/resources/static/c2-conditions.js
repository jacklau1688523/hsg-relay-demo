'use strict';
let c2ConditionTree = null;

let c2CondFields = [], c2CondProviders = [], c2CondVersion = null;
// 比较运算符的显示文案统一取自 operator-labels.js（下拉 option 的 value 仍是枚举编码）
const c2CondSplit = value => String(value||'').split(',').map(x=>x.trim()).filter(Boolean);
// 可选字段完全由元数据中心决定：已启用且适用规则含 C2 的字段全部进入下拉，运算符和可选值随字段定义走
function c2CondAvailableFields(){return c2CondFields.filter(f=>f.enabled&&c2CondSplit(f.allowedRules).includes('C2'));}
function c2CondValues(f){return f?.fieldCode==='candidateProviderCode'?c2CondProviders.map(p=>p.code):c2CondSplit(f?.valueOptions);}
function c2CondDefaultValue(f){return c2CondValues(f)[0]||(f?.dataType==='BOOLEAN'?'true':['DECIMAL','INTEGER'].includes(f?.dataType)?'0':f?.fieldCode==='flowCategory'?'STANDARD':'');}
function c2CondDefaultLeaf(){const f=c2CondAvailableFields()[0];return {field:f?.fieldCode||'',operator:c2CondSplit(f?.allowedOperators)[0]||'EQ',value:c2CondDefaultValue(f)};}
function c2CondDefaultRoot(){return {type:'GROUP',logic:'AND',providerScope:'ALL',providerCodes:[],children:[c2CondDefaultLeaf()]};}
const c2CondFolded=new WeakSet();
const c2CondRoots=()=>c2ConditionTree.children;
// 多个根条件组之间固定按 OR 合并：C2 附加条件是命中条件，每个根条件组是一条独立的限制，任一命中即 C2 不通过
// （需要同时满足的条件写在同一个根条件组的子条件组里）。服务端求值时也按 OR 合并，不采用这里保存的 logic。
const c2CondStored=()=>{const roots=JSON.parse(JSON.stringify(c2CondRoots()));roots.forEach(root=>{if(root.providerScope!=='SELECTED')root.providerCodes=[];});return roots.length===1?roots[0]:{type:'GROUP',logic:'OR',rootGroups:true,children:roots};};
function c2CondInitCondition(json){
 let saved;
 try{saved=json?JSON.parse(json):null;}catch(_){saved=null;}
 const roots=saved?.rootGroups&&Array.isArray(saved.children)?saved.children:[saved||c2CondDefaultRoot()];
 c2ConditionTree={type:'GROUP',logic:'OR',rootGroups:true,children:roots.map(root=>root?.children?root:{type:'GROUP',logic:'AND',children:[root||c2CondDefaultLeaf()]})};
 c2CondRoots().forEach(root=>{root.providerScope=root.providerScope==='SELECTED'?'SELECTED':'ALL';root.providerCodes=Array.isArray(root.providerCodes)?[...new Set(root.providerCodes.filter(Boolean))]:[];});
 c2CondRoots().forEach(root=>c2CondFolded.add(root));
 c2CondRenderTree();
 c2$('c2ConditionError').textContent='';c2$('c2ConditionGood').textContent='';
}
function c2CondNode(path){let n=c2ConditionTree;for(const part of path.split('.').filter(Boolean))n=n.children[Number(part)];return n;}
function c2CondRootAdd(){if(c2CondRoots().length>=10){alert('最多 10 个根条件组');return;}c2CondRoots().push(c2CondDefaultRoot());c2CondRenderTree();}
function c2CondRootCopy(index){if(c2CondRoots().length>=10){alert('最多 10 个根条件组');return;}const copy=JSON.parse(JSON.stringify(c2CondRoots()[index]));copy.alias=(copy.alias||`根条件组 ${index+1}`)+'（副本）';c2CondRoots().splice(index+1,0,copy);c2CondRenderTree();}
function c2CondRootDelete(index){if(c2CondRoots().length===1){alert('至少保留一个根条件组');return;}if(!confirm(`确定删除根条件组 ${index+1} 及组内全部条件？`))return;c2CondRoots().splice(index,1);c2CondRenderTree();}
function c2CondRootMove(index,direction){const target=index+direction;if(target<0||target>=c2CondRoots().length)return;[c2CondRoots()[index],c2CondRoots()[target]]=[c2CondRoots()[target],c2CondRoots()[index]];c2CondRenderTree();}
function c2CondScopeChange(index,scope){const root=c2CondRoots()[index];root.providerScope=scope==='SELECTED'?'SELECTED':'ALL';c2CondRenderTree();}
function c2CondProviderToggle(index,code,checked){const root=c2CondRoots()[index],codes=new Set(root.providerCodes||[]);checked?codes.add(code):codes.delete(code);root.providerCodes=[...codes];c2CondRenderTree();}
function c2CondProvidersSet(index,all){c2CondRoots()[index].providerCodes=all?c2CondProviders.map(p=>p.code):[];c2CondRenderTree();}
function c2CondProviderSearch(index,value){document.querySelectorAll(`[data-c2-provider-item="${index}"]`).forEach(item=>{item.hidden=!item.textContent.toLowerCase().includes(String(value||'').toLowerCase());});}
function c2CondRenderScope(root,index){
 const selected=root.providerScope==='SELECTED',codes=new Set(root.providerCodes||[]);
 return `<div class="c2-provider-scope"><div class="c2-provider-head"><div class="c2-provider-title">适用合作方</div><div class="c2-provider-radios"><label class="${selected?'':'active'}"><input type="radio" name="c2Scope-${index}" ${selected?'':'checked'} onchange="c2CondScopeChange(${index},'ALL')"><span>全部合作方</span></label><label class="${selected?'active':''}"><input type="radio" name="c2Scope-${index}" ${selected?'checked':''} onchange="c2CondScopeChange(${index},'SELECTED')"><span>指定合作方</span></label></div></div>${selected?`<div class="c2-provider-tools"><input class="c2-provider-search" placeholder="搜索合作方编码或名称" oninput="c2CondProviderSearch(${index},this.value)"><span class="c2-provider-count">已选 <b>${codes.size}</b> / ${c2CondProviders.length}</span><button type="button" class="btn secondary tiny" onclick="c2CondProvidersSet(${index},true)">全选</button><button type="button" class="btn secondary tiny" onclick="c2CondProvidersSet(${index},false)">清空</button></div><div class="c2-provider-grid">${c2CondProviders.map(p=>`<label class="${codes.has(p.code)?'selected':''}" data-c2-provider-item="${index}"><input type="checkbox" ${codes.has(p.code)?'checked':''} onchange="c2CondProviderToggle(${index},'${c2Esc(p.code)}',this.checked)"><span><b>${c2Esc(p.code)}</b><small>${c2Esc(p.name)}</small></span></label>`).join('')}</div>${codes.size?'':'<div class="c2-provider-warning">请选择至少一个适用合作方后再保存或校验。</div>'}`:''}</div>`;
}
function c2CondFold(path,button){const group=c2CondNode(path);c2CondFolded.has(group)?c2CondFolded.delete(group):c2CondFolded.add(group);const folded=c2CondFolded.has(group),box=button.closest('.c1-group');box.classList.toggle('is-folded',folded);box.querySelector(':scope > .c1-group-body').hidden=folded;box.querySelector(':scope > .c1-fold-summary').hidden=!folded;button.textContent=folded?'▸':'▾';button.setAttribute('aria-expanded',String(!folded));}
function c2CondFoldAll(folded){c2$('c2ConditionTree').querySelectorAll('[data-c2-fold]').forEach(button=>{const current=button.getAttribute('aria-expanded')==='false';if(current!==folded)c2CondFold(button.dataset.c2Fold,button);});}
function c2CondWrap(path,index){const group=c2CondNode(path);if(index<1||index>=group.children.length)return;if(path.split('.').length>=6){alert('最多 6 层条件组');return;}const pair=[group.children[index-1],group.children[index]];group.children.splice(index-1,2,{type:'GROUP',logic:group.logic,children:pair});c2CondRenderTree();}
function c2CondChangeJoin(path,index,logic){const group=c2CondNode(path);if(logic===group.logic)return;if(path.split('.').length>=6){alert('最多 6 层条件组');return;}const pair=[group.children[index-1],group.children[index]];if(pair.some(x=>!x))return;group.children.splice(index-1,2,{type:'GROUP',logic,children:pair});c2CondRenderTree();}
function c2CondUnwrap(path){const parts=path.split('.'),index=Number(parts.pop()),parent=c2CondNode(parts.join('.')),group=parent.children[index];if(parent.children.length-1+group.children.length>20){alert('单组最多 20 项');return;}if(group.logic!==parent.logic&&!confirm('拆开括号后组内关系将按外层条件组处理，判断结果可能变化。确定继续？'))return;parent.children.splice(index,1,...group.children);c2CondRenderTree();}
function c2CondRemove(path){const parts=path.split('.'),index=Number(parts.pop()),parent=c2CondNode(parts.join('.'));if(parent.children.length===1){alert('条件组至少保留一项');return;}parent.children.splice(index,1);c2CondRenderTree();}
function c2CondAdd(path,kind){const group=c2CondNode(path);if(group.children.length>=20){alert('每组最多20项');return;}if(kind==='group'&&path.split('.').filter(Boolean).length>=6){alert('最多6层条件组');return;}group.children.push(kind==='group'?{type:'GROUP',logic:'OR',children:[c2CondDefaultLeaf()]}:c2CondDefaultLeaf());c2CondRenderTree();}
// c2CondShown：上一次重绘时展示给操作员的提示（字段被停用 / 条件值失效），用于判断改值后是否需要重绘
let c2CondNotices=[],c2CondShown=[];
function c2CondHasOptions(node){const f=c2CondAvailableFields().find(x=>x.fieldCode===node.field);return !['IN','NOT_IN'].includes(node.operator)&&(f?.dataType==='BOOLEAN'||c2CondValues(f).length>0);}
function c2CondChange(path,key,value){const node=c2CondNode(path);node[key]=value;if(key==='field'){const f=c2CondAvailableFields().find(x=>x.fieldCode===value);node.operator=c2CondSplit(f?.allowedOperators)[0]||'EQ';node.value=c2CondDefaultValue(f);}if(key==='field'||key==='operator'||key==='logic'||(key==='value'&&c2CondShown.length&&c2CondHasOptions(node)))c2CondRenderTree();}
function c2CondMultiToggle(path,value,checked,input){
 const node=c2CondNode(path),values=c2CondSplit(node.value),set=new Set(values);checked?set.add(value):set.delete(value);node.value=[...set].join(',');
 const details=input.closest('.c2-multi'),summary=details?.querySelector('.c2-multi-value');if(summary)summary.textContent=node.value||'请选择';input.closest('label')?.classList.toggle('selected',checked);const count=details?.querySelector('.c2-multi-count');if(count)count.textContent=`已选 ${set.size} 项`;
 c2$('c2Compiled').textContent='条件已修改，请重新校验';c2$('c2ConditionGood').textContent='';
}
function c2CondRenderLeaf(node,path){
 const fields=c2CondAvailableFields(),f=fields.find(x=>x.fieldCode===node.field)||fields[0];if(!f)return '<div class="err">请先在元数据中心启用 C2 字段</div>';
 // 已保存条件引用的字段在元数据中心停用或不再适用 C2 时，换成当前首个可用字段，并在表达式区提示
 if(!fields.some(x=>x.fieldCode===node.field)){c2CondNotices.push(`字段 ${node.field||'（空）'} 已在元数据中心停用或不再适用 C2，对应条件已换成当前可用字段，请核对后再保存`);node.field=f.fieldCode;node.operator=c2CondSplit(f.allowedOperators)[0];node.value=c2CondDefaultValue(f);}
 const ops=c2CondSplit(f.allowedOperators);if(!ops.includes(node.operator))node.operator=ops[0];
 const enumValues=f.dataType==='BOOLEAN'?['true','false']:c2CondValues(f);
 const values=!['IN','NOT_IN'].includes(node.operator)?enumValues:[];
 // 还没有取值时（例如刚从 IN 的文本框切到 EQ）取第一个可选值，与下拉实际显示的保持一致
 if(values.length&&!String(node.value??'').trim())node.value=values[0];
 const current=String(node.value??'');
 // 已保存的条件值不在元数据中心当前可选值里时原样列出并标注，由操作员重新选择，不悄悄换成别的值
 const stale=values.length&&!values.includes(current);
 if(stale)c2CondNotices.push(`字段 ${f.fieldName} 的条件值「${current}」不在元数据中心当前可选值中，请重新选择`);
 const listed=stale?[current,...values]:values;
 const multi=['IN','NOT_IN'].includes(node.operator)&&enumValues.length;
 const selectedValues=c2CondSplit(node.value),multiValues=[...selectedValues.filter(v=>!enumValues.includes(v)),...enumValues];
 const control=multi?`<details class="c2-multi"><summary aria-label="条件值，多选"><span class="c2-multi-value">${c2Esc(selectedValues.join(',')||'请选择')}</span><span class="c2-multi-arrow">⌄</span></summary><div class="c2-multi-menu"><div class="c2-multi-options">${multiValues.map(v=>`<label class="${selectedValues.includes(v)?'selected':''}"><input type="checkbox" value="${c2Esc(v)}" ${selectedValues.includes(v)?'checked':''} onchange="c2CondMultiToggle('${path}',this.value,this.checked,this)"><span>${c2Esc(v)}</span>${!enumValues.includes(v)?'<small>已不在可选值中</small>':''}</label>`).join('')}</div><div class="c2-multi-foot"><span class="c2-multi-count">已选 ${selectedValues.length} 项</span><button type="button" class="btn secondary tiny" onclick="this.closest('details').removeAttribute('open')">完成</button></div></div></details>`:values.length?`<select aria-label="条件值" onchange="c2CondChange('${path}','value',this.value)">${listed.map(v=>`<option value="${c2Esc(v)}" ${v===current?'selected':''}>${c2Esc(v)}${stale&&v===current?'（已不在可选值中）':''}</option>`).join('')}</select>`:`<input aria-label="条件值" value="${c2Esc(node.value)}" placeholder="${['IN','NOT_IN'].includes(node.operator)?'多个值用逗号分隔':'输入条件值'}" oninput="c2CondChange('${path}','value',this.value)" ${['DECIMAL','INTEGER'].includes(f.dataType)?'type="number" step="any"':''}>`;
 const description=String(f.description||'暂无字段说明').trim(),helpId='c2FieldHelp-'+path.replaceAll('.','-');
 return `<div class="c1-line"><div class="c2-field-picker"><select aria-label="条件字段" onchange="c2CondChange('${path}','field',this.value)">${fields.map(x=>`<option value="${c2Esc(x.fieldCode)}" ${x.fieldCode===node.field?'selected':''}>${c2Esc(x.fieldName)}</option>`).join('')}</select><span class="c2-field-info" tabindex="0" role="button" aria-label="查看${c2Esc(f.fieldName)}的字段说明" aria-describedby="${helpId}">i</span><div class="c2-field-help" id="${helpId}" role="tooltip"><b>${c2Esc(f.fieldName)}</b><span>${c2Esc(description)}</span></div></div><select aria-label="比较方式" onchange="c2CondChange('${path}','operator',this.value)">${operatorOptionHtml(ops,node.operator)}</select>${control}<button type="button" class="btn secondary tiny" onclick="c2CondRemove('${path}')">✕</button></div>`;
}
function c2CondRenderGroup(group,path,depth=0){
 const logic=group.logic==='OR'?'OR':'AND';group.logic=logic;
 const folded=c2CondFolded.has(group);
 const head=`<div class="c1-head"><button type="button" class="c1-fold" data-c2-fold="${path}" aria-expanded="${!folded}" aria-label="${folded?'展开':'收起'}条件组" onclick="c2CondFold('${path}',this)">${folded?'▸':'▾'}</button><strong>${depth?'子条件组':'根条件组'}（${group.children.length} 项）</strong><select aria-label="条件组关系" onchange="c2CondChange('${path}','logic',this.value)"><option value="AND" ${logic==='AND'?'selected':''}>全部满足 AND</option><option value="OR" ${logic==='OR'?'selected':''}>任一满足 OR</option></select>${depth?`<button type="button" class="btn secondary tiny" onclick="c2CondUnwrap('${path}')">拆开括号</button><button type="button" class="btn secondary tiny" onclick="c2CondRemove('${path}')">删除子组</button>`:''}</div>`;
 const body=group.children.map((child,i)=>`${i?`<div class="c1-join"><select aria-label="第 ${i} 个条件连接符" onchange="c2CondChangeJoin('${path}',${i},this.value)"><option value="AND" ${logic==='AND'?'selected':''}>AND</option><option value="OR" ${logic==='OR'?'selected':''}>OR</option></select><button type="button" class="btn secondary tiny" onclick="c2CondWrap('${path}',${i})">（ ）括号分组</button></div>`:''}${child.children?c2CondRenderGroup(child,path?path+'.'+i:String(i),depth+1):c2CondRenderLeaf(child,path?path+'.'+i:String(i))}`).join('');
 const names=group.children.slice(0,3).map(child=>child.children?'子条件组':c2CondFields.find(f=>f.fieldCode===child.field)?.fieldName||child.field||'字段');
 return `<div class="c1-group${folded?' is-folded':''}">${head}<div class="c1-fold-summary" ${folded?'':'hidden'}>${logic} · ${c2Esc(names.join('、'))}${group.children.length>3?' 等':''}</div><div class="c1-group-body" ${folded?'hidden':''}>${depth?'<div class="c1-paren">（</div>':''}${body}${depth?'<div class="c1-paren">）</div>':''}<div class="actions"><button type="button" class="btn secondary tiny" onclick="c2CondAdd('${path}','leaf')">＋ 添加条件</button><button type="button" class="btn secondary tiny" onclick="c2CondAdd('${path}','group')">▧ 添加子条件组</button></div></div></div>`;
}
function c2CondRenderTree(){
 c2CondNotices=[];
 const roots=c2CondRoots();
 c2$('c2ConditionTree').innerHTML=`<div class="c1-rootbar"><span class="muted">根条件组 ${roots.length} 个，任一命中 OR（任一根条件组命中即 C2 不通过）</span><button type="button" class="btn secondary tiny" onclick="c2CondRootAdd()">＋ 新增根条件组</button></div>`+roots.map((root,index)=>`<div class="c1-root"><div class="c1-root-head"><input class="c1-alias" aria-label="根条件组 ${index+1} 别名" maxlength="30" placeholder="根条件组 ${index+1}（输入别名）" value="${c2Esc(root.alias||'')}" oninput="c2CondChange('${index}','alias',this.value)"><span class="muted c1-root-index">${index+1} / ${roots.length}</span><span class="c1-root-tools"><button type="button" class="btn secondary tiny" onclick="c2CondRootCopy(${index})">⧉ 复制</button><button type="button" class="btn secondary tiny" onclick="c2CondRootDelete(${index})" ${roots.length===1?'disabled':''}>✕ 删除</button><button type="button" class="btn secondary tiny" onclick="c2CondRootMove(${index},-1)" ${index===0?'disabled':''}>↑ 上移</button><button type="button" class="btn secondary tiny" onclick="c2CondRootMove(${index},1)" ${index===roots.length-1?'disabled':''}>↓ 下移</button></span></div>${c2CondRenderScope(root,index)}${c2CondRenderGroup(root,String(index))}</div>`).join('');
 c2CondShown=[...new Set(c2CondNotices)];c2CondNotices=[];
 c2$('c2Compiled').textContent=(c2CondShown.length?c2CondShown.join('\n')+'\n':'')+'条件已修改，请重新校验';
}

async function c2CondLoad() {
 try {
  const [config, fields, providers] = await Promise.all([c2Api('/condition'), fetch('/api/field-metadata').then(r=>r.json()),fetch('/api/providers').then(r=>r.json())]);
  c2CondFields=fields; c2CondProviders=providers; c2CondVersion=config.versionNo;
  c2CondInitCondition(config.conditionJson);
 } catch(error) { c2$('c2ConditionError').textContent=error.message; }
}
async function c2CondCompileCondition() {
 try {
  const out=await c2Api('/condition/compile',{method:'POST',body:JSON.stringify({tree:c2CondStored()})});
  c2$('c2Compiled').textContent=out.expression;
  c2$('c2ConditionError').textContent='';
 } catch(error) {
  c2$('c2Compiled').textContent='条件校验失败';
  c2$('c2ConditionError').textContent=error.message;
 }
}
async function c2CondSave() {
 c2$('c2ConditionError').textContent='';
 try {
  const sent=c2CondStored();
  const saved=await c2Api('/condition',{method:'PUT',body:JSON.stringify({tree:sent,versionNo:c2CondVersion})});
  if(c2CondRoots().length>1&&(!saved.conditionJson||JSON.parse(saved.conditionJson).rootGroups!==true))throw Error('服务端未保留多个根条件组，请重启服务后刷新页面再保存');
  c2CondVersion=saved.versionNo;
  c2$('c2ConditionGood').textContent='C2 附加条件已保存 · 版本 '+saved.versionNo;
 } catch(error) { c2$('c2ConditionError').textContent=error.message; }
}
c2CondLoad();
