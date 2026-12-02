'use strict';
let c1ConditionTree = null;
let c1ConditionConfig = null;
let c1CompiledExpression = null;
// 函数库数据（GET /function-metadata/available?ruleCode=C1）：受控取值路径、系统必检清单、可添加到条件的函数。
// 打开页面和打开「添加函数」时读取；读取失败不影响字段条件的配置，函数条件显示为不可用并说明原因。
let c1FunctionCatalog = null, c1FunctionCatalogError = '', c1FunctionTarget = null, c1FunctionDrafts = {}, c1FunctionResults = {};
// 展开状态只在页面内保存，不写入条件 JSON，也不影响已校验的表达式。
let c1FoldState = new WeakMap();
// 本编辑器只服务 C1。C1 已关闭「新增函数条件」：入口按钮不显示，会产生新 FUNCTION 节点的路径（添加函数、从表达式还原）一律拦住。
// 已有函数条件（历史规则）照常显示、编辑、保存和执行，加载 / 回放不受影响；C2–C10 的编辑器各有自己的组件，不受影响。
// 复用钩子：其他规则页（如 C6 交易限额）在加载本脚本前设置 window.C1_EDITOR_HOOKS，复用整套多根条件组编辑器，
// 不复制代码。未设置时全部取 C1 默认值，C1 页面行为不变。
const C1H = window.C1_EDITOR_HOOKS||{};
const c1RuleCode = C1H.ruleCode||'C1';
const c1AllowNewFunctions = ruleCode => C1H.allowNewFunctions!==undefined?!!C1H.allowNewFunctions:ruleCode !== 'C1';
const c1Section = () => C1H.sectionId||'conditionView';
const c1CompileUrl = () => C1H.compileUrl||'/c1/condition/compile';
const c1CompileBody = tree => C1H.compileBody?C1H.compileBody(tree):{tree};
const c1RuleName = () => C1H.ruleName||'C1';
// C1 页面专有的可选控件（如「格式化」按钮）：复用方页面可能没有，统一经此访问，避免空指针
const c1Optional = id => $(id)||c1Optional.blank;
c1Optional.blank={classList:{toggle(){},remove(){},contains(){return false;}},textContent:'',disabled:false};
const c1HasFunction = node => c1IsFunction(node) || (c1IsGroup(node) && node.children.some(c1HasFunction));
// 比较运算符的显示文案统一取自 operator-labels.js（下拉 option 的 value 仍是枚举编码）
const c1Sources = {CANDIDATE:'候选合作方',TRANSACTION:'本笔交易',CONTEXT:'规则上下文',FIELD:'元数据字段'};
const c1Split = value => String(value||'').split(',').map(x=>x.trim()).filter(Boolean);
// 节点类型与服务端一致：有子条件的是条件组 GROUP；带 functionCode 的是函数条件 FUNCTION；其余是字段条件 FIELD。
// 旧版保存的 JSON 不带 type，按同样的规则识别。
const c1IsGroup = node => Array.isArray(node.children)&&node.children.length>0;
const c1IsFunction = node => !c1IsGroup(node)&&(node.type==='FUNCTION'||!!node.functionCode);
// 可选字段完全由元数据中心决定：已启用且适用规则含 C1 的字段全部进入下拉，运算符和可选值随字段定义走
function c1Fields(){return fieldDefs.filter(f=>f.enabled&&c1Split(f.allowedRules).includes(c1RuleCode)&&(!C1H.fieldFilter||C1H.fieldFilter(f)));}
function c1DefaultValue(f){return f?.fieldCode==='candidateProviderCode'?(providers[0]?.code||''):c1Split(f?.valueOptions)[0]||(f?.dataType==='BOOLEAN'?'true':['DECIMAL','INTEGER'].includes(f?.dataType)?'0':f?.fieldCode==='flowCategory'?'STANDARD':'');}
function c1DefaultLeaf(){if(C1H.defaultLeaf)return C1H.defaultLeaf(c1Fields());const f=c1Fields()[0];return {type:'FIELD',field:f?.fieldCode||'',operator:c1Split(f?.allowedOperators)[0]||'EQ',value:c1DefaultValue(f)};}
const c1Function = code => c1FunctionCatalog?.functions.find(f=>f.functionCode===code)||null;
function c1FunctionName(code){
  if(!c1FunctionCatalog)return code||'（未指定函数）';
  return c1FunctionCatalog.functions.find(f=>f.functionCode===code)?.functionName||c1FunctionCatalog.required.find(r=>r.functionCode===code)?.functionName||code||'（未指定函数）';
}
// 字段下拉里的名称：绑定了函数的字段标注取值来源，操作员能看出这个条件不需要请求提供取值；
// 数据解析字段（集合）同样标注：取值来自字段解析器，条件是「集合是否包含条件值」
function c1FieldLabel(f){
  if(f.valueSource==='FUNCTION'&&f.functionCode)return `${f.fieldName}（ƒ ${c1FunctionName(f.functionCode)}）`;
  if(f.valueSource==='DATA_RESOLVER')return f.dataType==='STRING_SET'?`${f.fieldName}（集合 · 解析器取值）`:`${f.fieldName}（解析器取值）`;
  return f.fieldName;
}
// 集合实参的展示形态（服务端返回 source / materialized / size / sample）：来源、元素个数、前几个元素，不含完整名单
const c1CollectionView=v=>`集合 ${v.source||'—'}（${v.materialized?`${v.size} 个元素`:'未全量加载 · 成员查询'}）${Array.isArray(v.sample)&&v.sample.length?`：${v.sample.map(String).join(', ')}${v.size>v.sample.length?' …':''}`:''}`;
const c1Show = value => value===undefined||value===null?'—':typeof value==='object'?(c1IsCollection(value)?c1CollectionView(value):JSON.stringify(value)):String(value);
// 读取已保存的条件树：补上节点类型（旧 JSON 不带 type），函数条件的参数补成对象，页面内部统一使用同一种形态
function c1Normalize(node){
  if(c1IsGroup(node)){node.type='GROUP';node.children.forEach(c1Normalize);}
  else if(c1IsFunction(node)){node.type='FUNCTION';node.arguments={...(node.arguments||{})};}
  else node.type='FIELD';
  return node;
}
// 预览 / 编辑两种状态：进入页面和保存后是预览态（条件树的控件和操作按钮保留但置灰），点「编辑」后才能操作；取消则还原为已保存的条件。
// 右侧模拟校验面板不受这个状态影响。展开 / 收起只是查看方式，预览态下照常可用。
let c1Editing = false, c1ConfigLoaded = false;
function c1SetEditing(editing){
  c1Editing=editing;
  $(c1Section()).classList.toggle('is-preview',!editing);
  $('c1ModeBadge').textContent=editing?'编辑中':'预览';
  $('c1ModeBadge').className='badge '+(editing?'fail':'pending');
  $('c1EditButton').hidden=editing;
  $('c1CancelButton').hidden=!editing;
  // 保存按钮在预览态置灰；编辑态下由加载结果决定
  $('c1SaveButton').disabled=!editing||!c1ConfigLoaded;
  $('c1AppetiteCheckEnabled').disabled=!editing;
  c1Optional('c1ExclusionCheckEnabled').disabled=!editing;
  // 条件树重绘后按状态统一设置条件区控件的可用性（新增的节点也一样）：进入编辑态时重绘并恢复可用，回到预览态时置灰
  if(editing)c1RenderTree();else c1ApplyPreviewState();
}
// 预览态：条件区里的下拉、输入框和操作按钮（添加 / 删除 / 括号 / 校验 / 还原 / 保存）全部置灰，展开 / 收起除外
function c1ApplyPreviewState(){
  const controls=$('c1ConditionArea').querySelectorAll('select,input,button');
  if(c1Editing){
    // 编辑态：「校验并生成表达式」「从表达式还原」在条件树容器之外，不会随重绘恢复，这里统一解除置灰；「格式化」由表达式状态决定
    // 根条件组的删除（只剩一个时）和上移 / 下移（已到两端）是结构上的限制，重绘后仍保持置灰
    controls.forEach(el=>{if(!el.hasAttribute('data-c1-locked'))el.disabled=false;});
    c1Optional('c1FormatButton').disabled=!c1CompiledExpression;
    return;
  }
  // 预览态：条件区里的下拉、输入框和操作按钮全部置灰，展开 / 收起和「格式化」除外
  controls.forEach(el=>{if(el!==c1Optional('c1FormatButton')&&!el.classList.contains('c1-fold')&&!el.closest('.c1-fold-tools'))el.disabled=true;});
}
// 当前条件（含合作方准入规则校验、客户排除记录校验两个开关）是否与已保存的不同
function c1IsDirty(){
  const saved=c1FromStored(c1Normalize(JSON.parse(JSON.stringify(c1SavedTree()))));
  return JSON.stringify(saved)!==JSON.stringify(c1ConditionTree)||(!C1H.savedTree&&($('c1AppetiteCheckEnabled').checked!==(c1ConditionConfig?.appetiteCheckEnabled!==false)||$('c1ExclusionCheckEnabled').checked!==(c1ConditionConfig?.exclusionCheckEnabled===true)));
}
function c1SavedTree(){
  if(C1H.savedTree)return C1H.savedTree();
  let saved=null;
  try{saved=c1ConditionConfig?.conditionJson?JSON.parse(c1ConditionConfig.conditionJson):null;}catch(_){saved=null;}
  return saved||{logic:'AND',children:[c1DefaultLeaf()]};
}
function c1RestoreSaved(){
  if(C1H.savedTree){c1InitCondition(JSON.stringify(c1SavedTree()));return;}   // c1InitCondition 只接受 JSON 文本
  c1InitCondition(c1ConditionConfig?.conditionJson||null);
  $('c1AppetiteCheckEnabled').checked=c1ConditionConfig?.appetiteCheckEnabled!==false;
  $('c1ExclusionCheckEnabled').checked=c1ConditionConfig?.exclusionCheckEnabled===true;
}
function c1StartEditing(){
  if(C1H.savedTree){c1SetEditing(true);return;}
  if(!c1ConditionConfig)return;
  c1SetEditing(true);
}
function c1CancelEditing(){
  if(c1IsDirty()&&!confirm('条件尚未保存，取消后将还原为已保存的条件。确定取消吗？'))return;
  c1RestoreSaved();
  c1SetEditing(false);
  $('c1ConditionError').textContent='';$('c1ConditionGood').textContent='';
  c1PreviewExpression();
}
// 预览态自动校验一次已保存的条件，只读展示表达式，不保存
let c1PreviewRequest=0;
async function c1PreviewExpression(){
  const request=++c1PreviewRequest,box=$('c1Compiled');
  c1CompiledExpression=null;
  c1Optional('c1FormatButton').disabled=true;c1Optional('c1FormatButton').textContent='格式化';
  box.classList.remove('formatted');
  if(!c1ConditionConfig){box.textContent='';return;}
  box.textContent='正在生成已保存条件的表达式…';
  try{
    const out=await api(c1CompileUrl(),{method:'POST',body:JSON.stringify(c1CompileBody(c1ToStored(c1ConditionTree)))});
    if(request!==c1PreviewRequest||c1Editing)return;
    box.textContent=C1H.compileText?C1H.compileText(out):c1ExpressionText(out);
    c1Optional('c1FormatButton').disabled=!c1SingleExpression(out);
  }catch(error){
    if(request!==c1PreviewRequest||c1Editing)return;
    box.textContent=`已保存的条件按当前字段库 / 函数库不能执行：${error.message}`;
  }
}
// ---------- 多个根条件组 ----------
// 页面内部统一用「外层虚拟条件组」保存整棵配置：{type:'GROUP',rootGroups:true,children:[根条件组…]}，
// 路径 '' 指向虚拟组（不渲染），路径 'k' 指向第 k 个根条件组，'k.i…' 是它内部的条件（c1Node / c1Change 等沿用）。
// 落库形态：只有一个根条件组时就是这个 GROUP 本身（与旧版一致，别名非空时多一个 alias 属性）；
// 多于一个时保存虚拟组（rootGroups=true），各根条件组独立校验、独立求值，之间没有 AND / OR 配置。
// 早先版本保存的虚拟组带 logic（根组之间 AND / OR）：页面不再展示和修改它，原样保留、执行时仍按它合并，历史规则结果不变。
const c1MaxRootGroups = C1H.maxRoots||10;
const c1Roots = () => c1ConditionTree.children;
const c1DepthOf = path => path.split('.').filter(Boolean).length - 1;   // 根条件组为 0 层
// 已保存的 JSON → 页面内部形态：旧版单根 GROUP 自动包成只含一个根条件组的虚拟组；函数节点和旧 JSON 没有 alias / rootGroups
function c1FromStored(node){
  if(node.rootGroups===true){node.alias='';return node;}   // 旧虚拟组的 logic（如果有）原样保留
  return {type:'GROUP',alias:'',rootGroups:true,children:[node]};
}
// 页面内部形态 → 落库形态（保存、校验时提交的 tree）
function c1ToStored(tree){
  const copy=JSON.parse(JSON.stringify(tree));
  const clean=node=>{if(node.type==='GROUP')node.children.forEach(clean);if(node.alias==='')delete node.alias;};
  // 复用方（如 C6）要求始终提交虚拟组形态时，单根也不拆开
  if(C1H.alwaysRootGroups){clean(copy);copy.rootGroups=true;delete copy.alias;return copy;}
  if(copy.children.length===1){const root=copy.children[0];clean(root);return root;}
  clean(copy);copy.rootGroups=true;return copy;
}
function c1AddRoot(){
  if(c1Roots().length>=c1MaxRootGroups){alert(`最多 ${c1MaxRootGroups} 个根条件组`);return;}
  const root={type:'GROUP',logic:'AND',alias:'',children:[c1DefaultLeaf()]};
  if(C1H.onRootAdded)C1H.onRootAdded(root,c1Roots().length);
  c1Roots().push(root);
  c1RenderTree();
}
function c1RemoveRoot(index){
  const roots=c1Roots();
  if(roots.length<=1){alert('至少保留一个根条件组');return;}
  const root=roots[index];
  if(!confirm(`确定删除${root.alias?`「${root.alias}」`:`第 ${index+1} 个`}根条件组吗？组内 ${root.children.length} 项条件将一并删除。`))return;
  roots.splice(index,1);c1RenderTree();
}
function c1CopyRoot(index){
  const roots=c1Roots();
  if(roots.length>=c1MaxRootGroups){alert(`最多 ${c1MaxRootGroups} 个根条件组`);return;}
  const copy=JSON.parse(JSON.stringify(roots[index]));
  // 函数节点带的 id 是整棵树内唯一的：副本里的 id 清掉，保存 / 校验时由服务端重新编号；其它条件原样复制
  (function walk(node){if(c1IsFunction(node))delete node.id;else if(c1IsGroup(node))node.children.forEach(walk);})(copy);
  copy.alias=((copy.alias||'').replace(/（副本）$/,'')||`根条件组 ${index+1}`)+'（副本）';
  if(C1H.onRootCopied)C1H.onRootCopied(copy,roots[index]);
  roots.splice(index+1,0,copy);c1RenderTree();
}
function c1MoveRoot(index,step){
  const roots=c1Roots(),target=index+step;
  if(target<0||target>=roots.length)return;
  [roots[index],roots[target]]=[roots[target],roots[index]];c1RenderTree();
}
// 各根条件组（含内部子组）的最大层数，根条件组记 0 层
function c1MaxDepth(){
  const depth=node=>c1IsGroup(node)?Math.max(0,...node.children.map(child=>1+depth(child))):0;
  return Math.max(0,...c1Roots().map(depth));
}
// 根条件组标题栏：别名 + 复制 / 删除 / 排序；组内内容仍由 c1RenderGroup 渲染
function c1RenderRootHead(root,index){
  const total=c1Roots().length;
  const move=(step,label)=>`<button type="button" class="btn secondary tiny" onclick="c1MoveRoot(${index},${step})" ${((step<0&&index===0)||(step>0&&index===total-1))?'disabled data-c1-locked':''} aria-label="${label}">${label}</button>`;
  return `<div class="c1-root-head"><input class="c1-alias" aria-label="根条件组 ${index+1} 别名" maxlength="30" value="${esc(root.alias||'')}" placeholder="根条件组 ${index+1}（点此输入别名）" oninput="c1Change('${index}','alias',this.value)"><span class="muted c1-root-index">${index+1} / ${total}</span>${C1H.rootHeadExtra?C1H.rootHeadExtra(root,index):''}<span class="c1-root-tools"><button type="button" class="btn secondary tiny" onclick="c1CopyRoot(${index})" title="复制这个根条件组的全部条件">⧉ 复制</button><button type="button" class="btn secondary tiny" onclick="c1RemoveRoot(${index})" ${total<=1?'disabled data-c1-locked title="至少保留一个根条件组"':''}>✕ 删除</button>${move(-1,'↑ 上移')}${move(1,'↓ 下移')}</span></div>`;
}
function c1InitCondition(json){
  let saved=null;
  try{saved=json?JSON.parse(json):null;}catch(_){saved=null;}
  c1ConditionTree=c1FromStored(c1Normalize(saved||{logic:'AND',children:[c1DefaultLeaf()]}));
  c1FoldState=new WeakMap();
  c1RenderTree();
  $('c1ConditionError').textContent='';$('c1ConditionGood').textContent='';
}
function c1Node(path){let n=c1ConditionTree;for(const part of path.split('.').filter(Boolean))n=n.children[Number(part)];return n;}
function c1Remove(path){
  const parts=path.split('.'),index=Number(parts.pop()),parent=c1Node(parts.join('.'));
  if(parent.children.length===1){alert('条件组至少保留一项');return;}
  const node=parent.children[index];
  // 开启准入规则校验时，系统必检函数从条件树删除后仍按命中规则执行。
  const fn=c1IsFunction(node)?c1Function(node.functionCode):null;
  if(fn?.usagePolicy==='REQUIRED'&&!confirm(`${fn.functionName} 是准入规则校验开启时的必检函数：从条件树删除后，命中相应规则时仍会执行这项检查（${fn.requiredNote||''}）。\n这里只是不再把它的返回值作为条件参与比较。确定删除吗？`))return;
  parent.children.splice(index,1);c1RenderTree();
}
function c1Add(path,kind){
  const group=c1Node(path);
  if(group.children.length>=20){alert('每组最多20项');return;}
  if(kind==='function'){
    if(!c1AllowNewFunctions(c1RuleCode)){alert(`${c1RuleName()} 不开放新增函数条件，已有函数条件仍可正常编辑和保存`);return;}
    c1OpenFunctionPicker(path);return;
  }
  if(kind==='group'&&c1DepthOf(path)>=5){alert('最多6层条件组');return;}
  group.children.push(kind==='group'?{type:'GROUP',logic:'OR',children:[c1DefaultLeaf()]}:c1DefaultLeaf());c1RenderTree();
}
// c1Shown：上一次重绘时展示给操作员的提示（字段被停用 / 条件值失效），用于判断改值后是否需要重绘
let c1Notices=[],c1Shown=[];
function c1HasOptions(node){const f=c1Fields().find(x=>x.fieldCode===node.field);return !['IN','NOT_IN'].includes(node.operator)&&(f?.fieldCode==='candidateProviderCode'||f?.dataType==='BOOLEAN'||c1Split(f?.valueOptions).length>0);}
function c1Change(path,key,value){const node=c1Node(path);node[key]=value;if(key==='field'){const f=c1Fields().find(x=>x.fieldCode===value);node.operator=c1Split(f?.allowedOperators)[0]||'EQ';node.value=c1DefaultValue(f);}if(key==='field'||key==='operator'||key==='logic'||(key==='value'&&c1Shown.length&&c1HasOptions(node)))c1RenderTree();else c1InvalidateExpression();}
function c1InvalidateExpression(){
  c1CompiledExpression=null;
  $('c1Compiled').classList.remove('formatted');
  $('c1Compiled').textContent='条件已修改，请重新校验';
  c1Optional('c1FormatButton').disabled=true;
  c1Optional('c1FormatButton').textContent='格式化';
}
// 参数绑定：使用「来源 + 绑定」控件的参数保存为对象（{source, fieldCode}），其余沿用字符串（受控路径 / 字面量）
function c1SetArgument(path,code,value){
  const node=c1Node(path),p=c1Function(node.functionCode)?.parameters.find(x=>x.code===code);
  const mapping=c1Mapping(p,node.arguments?.[code])||(c1UnboundMapping(p,node.arguments?.[code])?c1DefaultMapping(p):null);
  node.arguments={...(node.arguments||{}),[code]:mapping?{...mapping,fieldCode:value}:value};
  c1InvalidateExpression();
}
// 改来源：可绑定项随来源变化（字段 ↔ 受控路径），取该来源下第一个类型一致的项
function c1SetArgumentSource(path,code,source){
  const node=c1Node(path),p=c1Function(node.functionCode)?.parameters.find(x=>x.code===code);
  node.arguments={...(node.arguments||{}),[code]:{source,fieldCode:c1BindingOptions(p,source)[0]?.value||''}};
  c1RenderTree();
}
function c1RemoveArgument(path,code){const node=c1Node(path);delete node.arguments[code];c1RenderTree();}
function c1RenderLeaf(node,path){
  const fields=c1Fields(),f=fields.find(x=>x.fieldCode===node.field)||fields[0];if(!f)return `<div class="err">请先在元数据中心启用 ${c1RuleCode} 字段</div>`;
  // 已保存条件引用的字段在元数据中心停用或不再适用 C1 时，换成当前首个可用字段，并在表达式区提示
  if(!fields.some(x=>x.fieldCode===node.field)){c1Notices.push(`字段 ${node.field||'（空）'} 已在元数据中心停用或不再适用 ${c1RuleCode}，对应条件已换成当前可用字段，请核对后再保存`);node.field=f.fieldCode;node.operator=c1Split(f.allowedOperators)[0];node.value=c1DefaultValue(f);}
  const ops=c1Split(f.allowedOperators);if(!ops.includes(node.operator))node.operator=ops[0];
  const values=!['IN','NOT_IN'].includes(node.operator)?(f.fieldCode==='candidateProviderCode'?providers.map(p=>p.code):f.dataType==='BOOLEAN'?['true','false']:c1Split(f.valueOptions)):[];
  // 还没有取值时（例如刚从 IN 的文本框切到 EQ）取第一个可选值，与下拉实际显示的保持一致
  if(values.length&&!String(node.value??'').trim())node.value=values[0];
  const current=String(node.value??'');
  // 已保存的条件值不在元数据中心当前可选值里时原样列出并标注，由操作员重新选择，不悄悄换成别的值
  const stale=values.length&&!values.includes(current);
  if(stale)c1Notices.push(`字段 ${f.fieldName} 的条件值「${current}」不在元数据中心当前可选值中，请重新选择`);
  const listed=stale?[current,...values]:values;
  const control=values.length?`<select aria-label="条件值" onchange="c1Change('${path}','value',this.value)">${listed.map(v=>`<option value="${esc(v)}" ${v===current?'selected':''}>${esc(v)}${stale&&v===current?'（已不在可选值中）':''}</option>`).join('')}</select>`:`<input aria-label="条件值" value="${esc(node.value)}" placeholder="${node.operator==='IN'?'多个值用逗号分隔':f.dataType==='STRING_SET'?'输入要判断的单个元素，如客户编号':'输入条件值'}" oninput="c1Change('${path}','value',this.value)" ${['DECIMAL','INTEGER'].includes(f.dataType)?'type="number" step="any"':''}>`;
  // 条件左侧：默认是「字段」下拉；宿主页面可通过 C1_EDITOR_HOOKS.leafLeft(node, path, fields) 换成自己的控件（如 C6 的「字段 + 字段」加法模式）
  const left = C1H.leafLeft ? C1H.leafLeft(node, path, fields) : `<select aria-label="条件字段" onchange="c1Change('${path}','field',this.value)">${fields.map(x=>`<option value="${esc(x.fieldCode)}" ${x.fieldCode===node.field?'selected':''}>${esc(c1FieldLabel(x))}</option>`).join('')}</select>`;
  return `<div class="c1-line">${left}<select aria-label="比较方式" onchange="c1Change('${path}','operator',this.value)">${operatorOptionHtml(ops,node.operator)}</select>${control}<button type="button" class="btn secondary tiny" onclick="c1Remove('${path}')" aria-label="删除条件">✕</button></div>${C1H.leafExtra?C1H.leafExtra(node,path):''}`;
}

// ---------- 函数条件 ----------

const c1UsageBadge = policy => policy==='REQUIRED'?'<span class="c1-badge">规则校验开启时必检</span>':'<span class="c1-badge optional">可选</span>';
// 比较方式下拉；action 为选项变化时执行的脚本
function c1OperatorControl(fn,operator,action){
  return `<select aria-label="比较方式" onchange="${action}">${operatorOptionHtml(fn.operators,operator)}</select>`;
}
// 期望值控件随函数返回类型走：布尔用下拉，数字 / 日期 / 文本用输入框；action 为取值变化时执行的脚本
function c1ValueControl(fn,value,action){
  const current=value===undefined||value===null?'':String(value);
  if(fn.returnType==='BOOLEAN')return `<select aria-label="期望值" onchange="${action}"><option value="true" ${current==='true'?'selected':''}>true</option><option value="false" ${current==='false'?'selected':''}>false</option></select>`;
  const numeric=['INTEGER','DECIMAL'].includes(fn.returnType);
  return `<input aria-label="期望值" type="${numeric?'number':'text'}" step="any" value="${esc(current)}" placeholder="${fn.returnType==='DATE'?'2026-11-25T10:15:30':numeric?'数值':'输入期望值'}" oninput="${action}">`;
}
// ---------- 参数的显式来源映射（集合类函数） ----------
// 参数声明 source 为 ANY / FIELD 时，绑定写成对象：{"source":"FIELD","fieldCode":"providerExcludedClientIds"} 取元数据字段的解析结果，
// {"source":"TRANSACTION","fieldCode":"clientId"} 取受控路径 transaction.clientId。来源和绑定项都由操作员显式选择，
// 不按参数名去猜取值路径；已保存的字符串绑定（受控路径 / 字面量）原样兼容。其余参数沿用字符串写法。
const c1ArgumentSources=['FIELD','CANDIDATE','TRANSACTION','CONTEXT'];
// 参数的中文名：已知角色给出名称（集合字段 / 比较元素），其余用参数编码
const c1ParamLabels={collection:'集合字段',element:'比较元素',leftCollection:'左侧集合',rightCollection:'右侧集合',providerCode:'合作方编码',clientId:'客户编号',decisionTime:'决策时间'};
const c1ParamLabel=p=>c1ParamLabels[p.code]||p.code;
// 可绑定为 FIELD 实参的字段：已启用、适用 C1、取值来源为数据解析（如集合字段，由字段解析器取数）
const c1DataFields=()=>fieldDefs.filter(f=>f.enabled&&f.valueSource==='DATA_RESOLVER'&&c1Split(f.allowedRules).includes(c1RuleCode));
// 参数允许的来源；标量参数默认先看本笔交易（如比较元素 ← 客户编号），集合参数先看元数据字段
const c1SourcesFor=p=>p.source==='ANY'?c1ArgumentSources:p.source==='FIELD'?['FIELD']:[p.source].filter(Boolean);
const c1SourceOrder=p=>p.type==='STRING_SET'?c1SourcesFor(p):['TRANSACTION','CANDIDATE','CONTEXT','FIELD'].filter(s=>c1SourcesFor(p).includes(s));
const c1IsCollection=v=>v&&typeof v==='object'&&'source' in v&&'materialized' in v;
const c1IsMapping=value=>value!==null&&typeof value==='object';
// 参数是否使用「来源 + 绑定」控件：声明为 ANY / FIELD 且尚未按字符串绑定，或已保存的绑定是对象
const c1UnboundMapping=(p,value)=>(p.source==='ANY'||p.source==='FIELD')&&!(typeof value==='string'&&value.trim());
const c1Explicit=(p,value)=>c1IsMapping(value)||c1UnboundMapping(p,value);
// 某个来源下类型匹配的可绑定项：FIELD 为数据解析字段，其余为该分组的受控取值路径（值为路径的最后一段，如 clientId）
function c1BindingOptions(p,source){
  if(source==='FIELD')return c1DataFields().filter(f=>f.dataType===p.type).map(f=>({value:f.fieldCode,label:`${f.fieldName}（${f.fieldCode}）`}));
  const prefix=String(source||'').toLowerCase()+'.';
  return (c1FunctionCatalog?.paths||[]).filter(x=>x.path.startsWith(prefix)&&x.type===p.type).map(x=>({value:x.path.slice(prefix.length),label:`${x.label}（${x.path}）`}));
}
// 尚未绑定时按来源顺序取第一个类型一致的项：集合 ← 合作方有效排除客户集合，比较元素 ← 本笔交易 客户编号
function c1DefaultMapping(p){
  for(const source of c1SourceOrder(p)){
    const first=c1BindingOptions(p,source)[0];
    if(first)return {source,fieldCode:first.value};
  }
  return {source:c1SourceOrder(p)[0]||'FIELD',fieldCode:''};
}
function c1Mapping(p,value){return c1IsMapping(value)?{source:String(value.source||'').toUpperCase(),fieldCode:String(value.fieldCode??value.path??'')}:null;}
const c1SourceOption=s=>s==='FIELD'?'元数据字段 FIELD':`${c1Sources[s]||s} ${s}`;
// 每个参数一个绑定控件：字符串写法是输入框（候选为受控取值路径 $candidate.providerCode，也可填字面量）；
// 显式映射是「来源 + 绑定」两个下拉。合法性由服务端校验。
// handlers.change(code) 返回绑定项变化的事件属性；handlers.source(code) 返回来源变化的事件属性；
// remover(code) 用于移除不在函数参数中的多余绑定（选择器里没有多余绑定，不传）。
function c1ArgumentControls(fn,bindings,handler,remover,handlers={}){
  const parameters=fn.parameters||[], known=parameters.map(p=>p.code);
  const extra=remover?Object.keys(bindings||{}).filter(code=>!known.includes(code)):[];
  return parameters.map(p=>{
    const value=bindings?.[p.code];
    const hint=[p.type,c1Sources[p.source]||p.source||''].filter(Boolean).join(' · ')+(p.defaultBinding?` · 默认 ${p.defaultBinding}`:'');
    const label=`${esc(c1ParamLabel(p))}${p.required?' <span class="c1-required-mark">*</span>':''} <span class="muted">${esc(p.code)} · ${esc(hint)}</span>`;
    if(c1Explicit(p,value)){
      const mapping=c1Mapping(p,value)||c1DefaultMapping(p),sources=c1SourcesFor(p);
      const knownSource=sources.includes(mapping.source),options=knownSource?c1BindingOptions(p,mapping.source):[];
      // 已保存的绑定不在当前可选项里（字段停用、类型改了、来源不适用）时原样列出并标注，由操作员重新选择，不悄悄换成别的
      const stale=mapping.fieldCode&&!options.some(o=>o.value===mapping.fieldCode);
      const listed=[...(stale?[{value:mapping.fieldCode,label:`${mapping.fieldCode}（当前不可用，请重新选择）`}]:[]),...options];
      const select=(name,action,disabled,items,current)=>`<select aria-label="参数 ${esc(p.code)} ${name}" onchange="${action||''}" ${disabled?'disabled':''}>${items.length?items.map(o=>`<option value="${esc(o.value)}" ${o.value===current?'selected':''}>${esc(o.label)}</option>`).join(''):'<option value="">（没有可绑定的项）</option>'}</select>`;
      return `<div class="c1-arg c1-arg-mapping"><label>${label}</label><div class="c1-mapping">${select('来源',handlers.source?.(p.code),sources.length<2,sources.map(s=>({value:s,label:c1SourceOption(s)})),mapping.source)}<span class="muted">‹</span>${select('绑定',handler(p.code).replace(/^oninput=/,'onchange='),!listed.length&&!stale,listed,mapping.fieldCode)}${stale||!knownSource?'<span class="err" style="padding:0">绑定已不可用</span>':''}</div></div>`;
    }
    return `<div class="c1-arg"><label>${label}</label><input list="c1PathOptions" aria-label="参数 ${esc(p.code)}" value="${esc(value??p.defaultBinding??'')}" placeholder="${p.required?'必填：选择受控路径或填写字面量':'可留空'}" ${handler(p.code)}></div>`;
  }).join('')+extra.map(code=>`<div class="c1-arg"><label>${esc(code)} <span class="err" style="padding:0">不在函数参数中</span></label><div style="display:flex;gap:6px"><input aria-label="参数 ${esc(code)}" value="${esc(bindings[code]??'')}" ${handler(code)}><button type="button" class="btn secondary tiny" onclick="${remover(code)}" aria-label="移除参数">✕</button></div></div>`).join('');
}
// 函数不可用（已停用 / 不再适用 C1 / 后端实现未注册 / 函数库数据未加载）：保留节点原样展示并提示，不悄悄换成别的函数
function c1RenderStaleFunction(node,path){
  const code=node.functionCode||'';
  c1Notices.push(c1FunctionCatalog
    ?`函数 ${code||'（空）'} 在函数库中已停用、不再适用 C1 或后端实现未注册，引用它的条件无法执行，请删除后按需重新添加`
    :'函数库数据未加载，函数条件暂不能编辑；请点击「↻ 刷新规则 / 字段库」重试');
  return `<div class="c1-fn stale"><div class="c1-line"><span class="c1-fnname">ƒ <b>${esc(c1FunctionName(code))}</b> <span class="muted">${esc(code)}</span><span class="badge fail">不可用</span></span><span>${esc(operatorLabel(node.operator))} ${esc(String(node.value??''))}</span><button type="button" class="btn secondary tiny" onclick="c1Remove('${path}')" aria-label="删除函数条件">✕</button></div></div>`;
}
// 函数节点的条件摘要：集合字段 ← … ｜ 比较元素 ← … ｜ 函数 … ｜ 比较条件 …
function c1FunctionSummary(fn,node){
  const item=p=>{
    const raw=node.arguments?.[p.code],mapping=c1Mapping(p,raw);
    const bound=mapping?c1BindingOptions(p,mapping.source).find(o=>o.value===mapping.fieldCode)?.label||(mapping.fieldCode?`${mapping.fieldCode}（当前不可用）`:'（未选择）'):String(raw??p.defaultBinding??'（未绑定）');
    return `${esc(c1ParamLabel(p))} ← ${esc(mapping&&c1SourcesFor(p).includes(mapping.source)?c1Sources[mapping.source]+' · ':'')}${esc(bound)}`;
  };
  return `函数 ${esc(fn.functionName)}（${esc(fn.functionCode)}）｜${(fn.parameters||[]).map(item).join('｜')}｜比较条件 ${esc(operatorLabel(node.operator))} ${esc(String(node.value??''))}`;
}
function c1RenderFunction(node,path){
  const fn=c1Function(node.functionCode);
  if(!fn)return c1RenderStaleFunction(node,path);
  const operators=fn.operators.length?fn.operators:['EQ','NE'];
  if(!operators.includes(node.operator))node.operator=operators[0];
  const folded=c1FoldState.get(node)===true;
  return `<div class="c1-fn${folded?' is-folded':''}"><div class="c1-line"><button type="button" class="c1-fold" data-c1-fold="${esc(path)}" aria-label="${folded?'展开':'收起'}函数参数：${esc(fn.functionName)}" aria-expanded="${!folded}" onclick="c1ToggleFold('${path}',this)">${folded?'▸':'▾'}</button><span class="c1-fnname">ƒ <b>${esc(fn.functionName)}</b> <span class="muted">${esc(fn.functionCode)}</span>${c1UsageBadge(fn.usagePolicy)}</span>${c1OperatorControl({operators},node.operator,`c1Change('${path}','operator',this.value)`)}${c1ValueControl(fn,node.value,`c1Change('${path}','value',this.value)`)}<button type="button" class="btn secondary tiny" onclick="c1Remove('${path}')" aria-label="删除函数条件">✕</button></div><div class="c1-fold-summary" ${folded?'':'hidden'}>参数 ${fn.parameters.length} 项 · 返回 ${esc(fn.returnType)} · 来源 ${esc(fn.dataSource||'—')}</div><div class="c1-fn-body" ${folded?'hidden':''}><div class="c1-args">${c1ArgumentControls(fn,node.arguments,code=>`oninput="c1SetArgument('${path}','${esc(code)}',this.value)"`,code=>`c1RemoveArgument('${path}','${esc(code)}')`,{source:code=>`c1SetArgumentSource('${path}','${esc(code)}',this.value)`})}</div><div class="muted">返回 ${esc(fn.returnType)} · 数据来源 ${esc(fn.dataSource||'—')}</div><div class="muted c1-summary">${c1FunctionSummary(fn,node)}</div></div></div>`;
}

// ---------- 条件树 ----------

function c1ScopeGroup(path,providerCode){
  if(!providerCode)return;
  if(!providers.some(p=>p.code===providerCode)){alert('请选择有效合作方');return;}
  if(!c1Fields().some(f=>f.fieldCode==='candidateProviderCode')){alert('字段库中尚未启用「候选合作方」字段，请刷新字段库');return;}
  const parts=path.split('.'),index=Number(parts.pop()),parent=c1Node(parts.join('.'));
  const original=parent.children[index];
  const providerCondition=operator=>({type:'FIELD',field:'candidateProviderCode',operator,value:providerCode});
  // 其他合作方直接通过本组；指定合作方才执行原有币种、国家等条件。
  parent.children[index]={type:'GROUP',logic:'OR',children:[providerCondition('NE'),{type:'GROUP',logic:'AND',children:[providerCondition('EQ'),original]}]};
  c1RenderTree();
}
// 点击连接符旁的「（ ）」时，把它两侧现有条件放进一个新条件组；不复制条件，也不改变初始求值结果。
function c1WrapPair(path,index){
  const parent=c1Node(path),depth=c1DepthOf(path);
  if(index<1||index>=parent.children.length)return;
  const subtreeDepth=node=>c1IsGroup(node)?1+Math.max(...node.children.map(subtreeDepth)):0;
  if(depth+2+Math.max(subtreeDepth(parent.children[index-1]),subtreeDepth(parent.children[index]))>6){alert('最多6层条件组，无法再给这两项加括号');return;}
  const pair=parent.children.slice(index-1,index+1);
  parent.children.splice(index-1,2,{type:'GROUP',logic:parent.logic,children:pair});
  c1RenderTree();
}
function c1UnwrapGroup(path){
  const parts=path.split('.'),index=Number(parts.pop()),parent=c1Node(parts.join('.'));
  const group=parent.children[index];
  if(!c1IsGroup(group))return;
  if(parent.children.length-1+group.children.length>20){alert('拆开后单组条件会超过20项');return;}
  if(group.logic!==parent.logic&&!confirm('拆开括号后，组内 AND/OR 将改为外层关系，条件结果可能变化。确定继续吗？'))return;
  parent.children.splice(index,1,...group.children);
  c1RenderTree();
}
// 条件树的同一个 GROUP 只有一个 logic。修改单个连接符时，把其它同逻辑的相邻项保留为括号组。
// AND 优先于 OR：A AND B AND C 改第一个连接符为 OR，形成 A OR (B AND C)。
function c1ChangeJoin(path,index,nextLogic){
  const parent=c1Node(path),beforeLogic=parent.logic,beforeChildren=parent.children;
  if(index<1||index>=beforeChildren.length||!['AND','OR'].includes(nextLogic)||nextLogic===beforeLogic)return;
  const grouped=(children,logic)=>children.length===1?children[0]:{type:'GROUP',logic,children};
  if(beforeLogic==='AND'){
    parent.logic='OR';
    parent.children=[grouped(beforeChildren.slice(0,index),'AND'),grouped(beforeChildren.slice(index),'AND')];
  }else{
    parent.logic=beforeChildren.length===2?'AND':'OR';
    parent.children=beforeChildren.length===2?beforeChildren:
      [...beforeChildren.slice(0,index-1),{type:'GROUP',logic:'AND',children:beforeChildren.slice(index-1,index+1)},...beforeChildren.slice(index+1)];
  }
  if(c1MaxDepth()>6){
    parent.logic=beforeLogic;parent.children=beforeChildren;
    alert('最多6层条件组，无法单独修改此连接符');return;
  }
  c1RenderTree();
}
function c1RenderGroup(group,path,depth=0,title=''){
  const logic=group.logic==='OR'?'OR':'AND';group.logic=logic;
  const folded=c1FoldState.get(group)===true;
  const scope=!C1H.hideScopeGroup&&depth&&depth<=3&&providers.length?`<select aria-label="按合作方限定本组" title="其他合作方通过本组，选中合作方才检查本组条件" onchange="c1ScopeGroup('${path}',this.value)"><option value="">按合作方限定本组…</option>${providers.map(p=>`<option value="${esc(p.code)}">${esc(p.code)} · ${esc(p.name)}</option>`).join('')}</select>`:'';
  const head=`<div class="c1-head"><button type="button" class="c1-fold" data-c1-fold="${esc(path)}" aria-label="${folded?'展开':'收起'}${depth?'子':'根'}条件组" aria-expanded="${!folded}" onclick="c1ToggleFold('${path}',this)">${folded?'▸':'▾'}</button><strong>${depth?'子条件组':title||'根条件组'}（${group.children.length} 项）</strong><select aria-label="条件组关系" onchange="c1Change('${path}','logic',this.value)"><option value="AND" ${logic==='AND'?'selected':''}>全部满足 AND</option><option value="OR" ${logic==='OR'?'selected':''}>任一满足 OR</option></select>${scope}${depth?`<button type="button" class="btn secondary tiny" onclick="c1UnwrapGroup('${path}')">拆开括号</button><button type="button" class="btn secondary tiny" onclick="c1Remove('${path}')">删除子组</button>`:''}</div>`;
  // 嵌套的条件组排在前面，字段 / 函数条件排在后面，保持根条件组与子条件组的显示顺序稳定
  const body=group.children.map((child,i)=>`${i?`<div class="c1-join"><select aria-label="第 ${i} 个条件连接符" title="单独修改此连接符；其它关系自动保留在括号组中" onchange="c1ChangeJoin('${path}',${i},this.value)"><option value="AND" ${logic==='AND'?'selected':''}>AND</option><option value="OR" ${logic==='OR'?'selected':''}>OR</option></select><button type="button" class="btn secondary tiny" title="将连接符两侧的条件放入同一括号组" aria-label="将两侧条件用括号分组" onclick="c1WrapPair('${path}',${i})">（ ）括号分组</button></div>`:''}${c1IsGroup(child)?c1RenderGroup(child,path?path+'.'+i:String(i),depth+1):c1IsFunction(child)?c1RenderFunction(child,path?path+'.'+i:String(i)):c1RenderLeaf(child,path?path+'.'+i:String(i))}`).join('');
  const names=group.children.slice(0,3).map(child=>c1IsGroup(child)?'子条件组':c1IsFunction(child)?`ƒ ${c1FunctionName(child.functionCode)}`:c1Fields().find(f=>f.fieldCode===child.field)?.fieldName||child.field||'字段');
  const summary=`<div class="c1-fold-summary" ${folded?'':'hidden'}>${esc(logic)} · ${esc(names.join('、'))}${group.children.length>3?' 等':''}</div>`;
  return `<div class="c1-group${folded?' is-folded':''}">${head}${summary}<div class="c1-group-body" ${folded?'hidden':''}>${depth?'<div class="c1-paren c1-paren-open">（</div>':''}${body}${depth?'<div class="c1-paren c1-paren-close">）</div>':''}<div class="actions"><button type="button" class="btn secondary tiny" onclick="c1Add('${path}','leaf')">＋ 添加条件</button><button type="button" class="btn secondary tiny" onclick="c1Add('${path}','group')">▧ 添加子条件组</button>${c1AllowNewFunctions(c1RuleCode)?`<button type="button" class="btn secondary tiny" onclick="c1Add('${path}','function')">ƒ 添加函数</button>`:''}</div></div></div>`;
}
function c1ToggleFold(path,button){
  const node=c1Node(path),folded=c1FoldState.get(node)!==true;
  c1FoldState.set(node,folded);
  const box=button.closest('.c1-group,.c1-fn');
  box.classList.toggle('is-folded',folded);
  box.querySelector(':scope > .c1-group-body, :scope > .c1-fn-body').hidden=folded;
  box.querySelector(':scope > .c1-fold-summary').hidden=!folded;
  button.textContent=folded?'▸':'▾';
  button.setAttribute('aria-expanded',String(!folded));
  button.setAttribute('aria-label',`${folded?'展开':'收起'}${c1IsGroup(node)?c1DepthOf(path)?'子条件组':'根条件组':'函数参数：'+c1FunctionName(node.functionCode)}`);
}
function c1FoldAll(folded){
  $('c1ConditionTree').querySelectorAll('button[data-c1-fold]').forEach(button=>{
    if((button.getAttribute('aria-expanded')==='false')!==folded)c1ToggleFold(button.dataset.c1Fold,button);
  });
}
function c1RenderTree(){
  c1Notices=[];
  // 多个根条件组：每个根组一套（标题栏 + 原有的条件组编辑器），根组之间没有 AND / OR 配置
  const roots=c1Roots();
  $('c1ConditionTree').innerHTML=`<div class="c1-rootbar"><span class="muted">${C1H.rootLabel||'根条件组'} ${roots.length} 个${roots.length>1?'，各自独立校验':''}</span><button type="button" class="btn secondary tiny" onclick="c1AddRoot()">＋ 新增${C1H.rootLabel||'根条件组'}</button></div>`
    +roots.map((root,index)=>`<div class="c1-root" data-c1-root="${index}">${c1RenderRootHead(root,index)}${c1RenderGroup(root,String(index),0)}</div>`).join('');
  c1Shown=[...new Set(c1Notices)];c1Notices=[];
  c1InvalidateExpression();
  $('c1Compiled').textContent=(c1Shown.length?c1Shown.join('\n')+'\n':'')+(c1Editing?'条件已修改，请重新校验':'预览中：点击「编辑」后才能修改条件');
  if(!C1H.skipFunctionCatalog)c1RenderRequired();
  c1ApplyPreviewState();
}
// 系统必检清单：只读展示 C1 执行器在代码里强制执行的检查，不提供删除
function c1RenderRequired(){
  const box=$('c1RequiredList');
  if(!box||C1H.skipFunctionCatalog)return;
  if(!c1FunctionCatalog){box.innerHTML=`<div class="muted">${esc(c1FunctionCatalogError?'函数库数据未加载：'+c1FunctionCatalogError:'')}</div>`;return;}
  const addable=new Set(c1FunctionCatalog.functions.map(f=>f.functionCode));
  box.innerHTML=`<div class="tablewrap"><table class="c1-table"><thead><tr><th>函数</th><th>开启合作方准入规则校验时的检查</th><th>添加到条件树</th></tr></thead><tbody>${c1FunctionCatalog.required.map(r=>`<tr><td><b>${esc(r.functionName)}</b><br><span class="muted">${esc(r.functionCode)}</span></td><td>${esc(r.note)}</td><td>${addable.has(r.functionCode)?'<span class="badge pass">可以</span>':'<span class="muted">当前不可添加（已停用或由执行器内部落实）</span>'}</td></tr>`).join('')}</tbody></table></div>`;
}
// 受控取值路径下拉候选（参数绑定输入框共用）
function c1RenderPathOptions(){
  if(!$('c1PathOptions'))return;
  $('c1PathOptions').innerHTML=(c1FunctionCatalog?.paths||[]).map(p=>`<option value="$${esc(p.path)}">${esc(p.label)}（${esc(p.type)}）</option>`).join('');
}
async function c1LoadFunctionCatalog(){
  if(C1H.skipFunctionCatalog){c1FunctionCatalog=null;c1FunctionCatalogError='';c1RenderPathOptions();return;}
  try{c1FunctionCatalog=await api('/function-metadata/available?ruleCode='+encodeURIComponent(c1RuleCode));c1FunctionCatalogError='';}
  catch(error){c1FunctionCatalog=null;c1FunctionCatalogError=error.message;}
  c1RenderPathOptions();
}
// 只拆条件组的 && / ||；函数调用参数和引号中的括号、运算符保持原样。
function c1BooleanParts(text){
  const parts=[],operators=[];let depth=0,quote='',escaped=false,start=0;
  for(let i=0;i<text.length;i++){
    const ch=text[i];
    if(quote){if(escaped)escaped=false;else if(ch==='\\')escaped=true;else if(ch===quote)quote='';continue;}
    if(ch==='\''||ch==='"'){quote=ch;continue;}
    if(ch==='('){depth++;continue;}
    if(ch===')'){depth--;continue;}
    if(depth===0&&(text.slice(i,i+2)==='&&'||text.slice(i,i+2)==='||')){
      parts.push(text.slice(start,i).trim());operators.push(text.slice(i,i+2));i++;start=i+1;
    }
  }
  parts.push(text.slice(start).trim());return {parts,operators};
}
function c1OuterParens(text){
  if(!text.startsWith('(')||!text.endsWith(')'))return false;
  let depth=0,quote='',escaped=false;
  for(let i=0;i<text.length;i++){
    const ch=text[i];
    if(quote){if(escaped)escaped=false;else if(ch==='\\')escaped=true;else if(ch===quote)quote='';continue;}
    if(ch==='\''||ch==='"'){quote=ch;continue;}
    if(ch==='(')depth++;else if(ch===')'&&--depth===0&&i<text.length-1)return false;
  }
  return depth===0;
}
function c1PrettyExpression(text,level=0){
  const value=String(text).trim(),wrapped=c1OuterParens(value),inner=wrapped?value.slice(1,-1).trim():value;
  const {parts,operators}=c1BooleanParts(inner);
  if(parts.length===1){
    if(!wrapped||!c1OuterParens(inner))return value;
    const nested=c1PrettyExpression(inner,level+1);
    return nested.includes('\n')?`(\n${'  '.repeat(level+1)}${nested}\n${'  '.repeat(level)})`:value;
  }
  const lines=parts.map((part,i)=>`${'  '.repeat(level+1)}${i?operators[i-1]+' ':''}${c1PrettyExpression(part,level+1)}`);
  return `${wrapped?'(\n':''}${lines.join('\n')}${wrapped?'\n'+'  '.repeat(level)+')':''}`;
}
function c1ToggleExpressionFormat(){
  if(!c1CompiledExpression)return;
  const box=$('c1Compiled'),button=c1Optional('c1FormatButton'),formatted=!box.classList.contains('formatted');
  box.classList.toggle('formatted',formatted);
  box.textContent=formatted?c1PrettyExpression(c1CompiledExpression):c1CompiledExpression;
  button.textContent=formatted?'查看原始':'格式化';
}
function c1OpenExpressionImport(){
  // 多个根条件组各自是一个表达式，没法拼成一条：此时留空由使用者粘贴；单根条件组仍带入当前表达式
  $('c1ExpressionImportText').value=c1CompiledExpression?c1PrettyExpression(c1CompiledExpression):'';
  $('c1ExpressionImportError').textContent='';
  $('c1ExpressionImport').classList.add('show');
  $('c1ExpressionImportText').focus();
}
function c1CloseExpressionImport(){$('c1ExpressionImport').classList.remove('show');}
// Only parse the expression syntax emitted by this editor. Never evaluate pasted JavaScript/Aviator text.
function c1SplitTopLevel(text,separator){
  const parts=[];let depth=0,quote='',escaped=false,start=0;
  for(let i=0;i<text.length;i++){
    const ch=text[i];
    if(quote){if(escaped)escaped=false;else if(ch==='\\')escaped=true;else if(ch===quote)quote='';continue;}
    if(ch==='\''||ch==='"'){quote=ch;continue;}
    if(ch==='('){depth++;continue;}
    if(ch===')'){if(--depth<0)throw Error('括号不匹配');continue;}
    if(depth===0&&text.startsWith(separator,i)){
      const part=text.slice(start,i).trim();if(!part)throw Error('连接符两侧必须有条件');
      parts.push(part);i+=separator.length-1;start=i+1;
    }
  }
  if(quote||depth)throw Error(quote?'引号未闭合':'括号不匹配');
  const last=text.slice(start).trim();if(!last)throw Error('表达式末尾缺少条件');
  return [...parts,last];
}
function c1ParseLiteral(text){
  const raw=text.trim();
  if(/^'(?:[^'\\]|\\.)*'$/.test(raw)||/^"(?:[^"\\]|\\.)*"$/.test(raw))
    return raw.slice(1,-1).replace(/\\(['"\\])/g,'$1');
  if(/^(?:true|false|-?\d+(?:\.\d+)?)$/.test(raw))return raw;
  throw Error(`不支持的比较值：${raw.slice(0,50)}`);
}
function c1ParseComparison(text){
  let depth=0,quote='',escaped=false,at=-1,symbol='';
  for(let i=0;i<text.length;i++){
    const ch=text[i];
    if(quote){if(escaped)escaped=false;else if(ch==='\\')escaped=true;else if(ch===quote)quote='';continue;}
    if(ch==='\''||ch==='"'){quote=ch;continue;}
    if(ch==='('){depth++;continue;}if(ch===')'){depth--;continue;}
    if(depth===0){const match=/^(==|!=|>=|<=|>|<)/.exec(text.slice(i));if(match){at=i;symbol=match[1];break;}}
  }
  if(at<0)throw Error(`找不到比较运算符：${text.slice(0,70)}`);
  const left=text.slice(0,at).trim(),value=c1ParseLiteral(text.slice(at+symbol.length));
  const operator={'==':'EQ','!=':'NE','>':'GT','>=':'GTE','<':'LT','<=':'LTE'}[symbol];
  const call=/^([A-Za-z][A-Za-z0-9_]*)\((.*)\)$/s.exec(left);
  if(!call){
    if(!/^[A-Za-z][A-Za-z0-9_]*$/.test(left))throw Error(`不支持的字段写法：${left.slice(0,70)}`);
    const field=c1Fields().find(f=>f.fieldCode===left);
    if(!field)throw Error(`字段库中没有已启用的 C1 字段：${left}`);
    if(!c1Split(field.allowedOperators).includes(operator))throw Error(`字段 ${left} 不支持 ${symbol}`);
    return {type:'FIELD',field:left,operator,value};
  }
  const fn=c1Function(call[1]);if(!fn)throw Error(`函数库中没有可用于 C1 的函数：${call[1]}`);
  if(!fn.operators.includes(operator))throw Error(`函数 ${call[1]} 不支持 ${symbol}`);
  const args={};
  for(const item of c1SplitTopLevel(call[2],',')){
    const match=/^([A-Za-z][A-Za-z0-9_]*)\s*=\s*(.+)$/s.exec(item);
    if(!match)throw Error(`函数 ${call[1]} 的参数写法无效：${item.slice(0,70)}`);
    const param=fn.parameters.find(p=>p.code===match[1]);
    if(!param)throw Error(`函数 ${call[1]} 没有参数 ${match[1]}`);
    const raw=match[2].trim();
    if(c1DataFields().some(f=>f.fieldCode===raw)&&c1SourcesFor(param).includes('FIELD'))
      args[match[1]]={source:'FIELD',fieldCode:raw};
    else if(raw.startsWith('$'))args[match[1]]=raw;
    else args[match[1]]=c1ParseLiteral(raw);
  }
  return {type:'FUNCTION',functionCode:call[1],arguments:args,operator,value};
}
function c1ParseExpression(text){
  let value=String(text).trim();if(!value)throw Error('请先粘贴表达式');
  if(c1OuterParens(value))value=value.slice(1,-1).trim();
  const ors=c1SplitTopLevel(value,'||');
  if(ors.length>1)return {type:'GROUP',logic:'OR',children:ors.map(c1ParseExpression)};
  const ands=c1SplitTopLevel(value,'&&');
  if(ands.length>1)return {type:'GROUP',logic:'AND',children:ands.map(c1ParseExpression)};
  if(c1OuterParens(value))return c1ParseExpression(value);
  return c1ParseComparison(value);
}
async function c1ImportExpression(){
  const button=$('c1ExpressionImportButton'),errorBox=$('c1ExpressionImportError');
  errorBox.textContent='';button.disabled=true;
  try{
    if(!c1FunctionCatalog)await c1LoadFunctionCatalog();
    const parsed=c1ParseExpression($('c1ExpressionImportText').value);
    // 从表达式还原不能给 C1 带入新的函数条件
    if(c1HasFunction(parsed)&&!c1AllowNewFunctions(c1RuleCode))throw Error(`${c1RuleName()} 不开放新增函数条件：表达式里不能包含函数调用，请去掉函数调用后再还原`);
    const tree=c1IsGroup(parsed)?parsed:{type:'GROUP',logic:'AND',children:[parsed]};
    // 表达式只记录条件和 AND / OR，根条件组的别名、分组方式无法从表达式还原：当前配置有多个根条件组或设置了别名时先说明再替换
    const roots=c1Roots();
    if((roots.length>1||roots.some(root=>root.alias))&&!confirm(`从表达式还原会用还原出的条件替换当前全部 ${roots.length} 个根条件组${roots.some(root=>root.alias)?'，根条件组的别名不会保留':''}。确定继续吗？`))return;
    const out=await api(c1CompileUrl(),{method:'POST',body:JSON.stringify(c1CompileBody(tree))});
    c1ConditionTree=c1FromStored(c1Normalize(tree));c1RenderTree();
    c1CompiledExpression=out.expression;
    $('c1Compiled').textContent=out.expression;
    c1Optional('c1FormatButton').disabled=false;
    $('c1ConditionError').textContent='';
    $('c1ConditionGood').textContent='表达式已还原到条件区，请核对后保存条件配置';
    c1CloseExpressionImport();
  }catch(error){errorBox.textContent=error.message;}
  finally{button.disabled=false;}
}
// 校验接口的返回：多个根条件组且没有合并方式时带 roots（各根条件组自己的表达式），逐组一行显示；否则是整体一个表达式
function c1SingleExpression(out){return !Array.isArray(out.roots)||out.roots.length<=1;}
function c1ExpressionText(out){
  if(c1SingleExpression(out))return out.expression;
  return out.roots.map(root=>`${C1H.rootLabel||'根条件组'} ${root.index+1}${root.alias?`（${root.alias}）`:''}：${root.expression}`).join('\n');
}
async function c1CompileCondition(){
  const snapshot=JSON.stringify(c1ConditionTree);
  try{
    const out=await api(c1CompileUrl(),{method:'POST',body:JSON.stringify(c1CompileBody(c1ToStored(c1ConditionTree)))});
    if(snapshot!==JSON.stringify(c1ConditionTree))return;
    c1CompiledExpression=c1SingleExpression(out)?out.expression:null;
    $('c1Compiled').classList.remove('formatted');
    $('c1Compiled').textContent=C1H.compileText?C1H.compileText(out):c1ExpressionText(out);
    c1Optional('c1FormatButton').disabled=!c1SingleExpression(out);
    c1Optional('c1FormatButton').textContent='格式化';
    $('c1ConditionError').textContent='';
  }catch(error){
    if(snapshot!==JSON.stringify(c1ConditionTree))return;
    c1CompiledExpression=null;
    c1Optional('c1FormatButton').disabled=true;
    c1Optional('c1FormatButton').textContent='格式化';
    $('c1Compiled').classList.remove('formatted');
    $('c1Compiled').textContent='条件校验失败';
    $('c1ConditionError').textContent=error.message;
  }
}
async function c1LoadConditionRules(){
  try{
   // 左侧是 C1 全局过滤条件，与右侧模拟选择及具体合作方准入规则相互独立
   fieldDefs=await api('/field-metadata');
   if(C1H.load)await C1H.load();else c1ConditionConfig=await api('/c1/condition');
   await c1LoadFunctionCatalog();
   c1RestoreSaved();
  }catch(error){$('c1ConditionError').textContent=error.message;return;}
  // 载入 / 刷新后回到预览态，右侧模拟面板不受影响
  c1ConfigLoaded=true;
  c1SetEditing(false);
  c1PreviewExpression();
}
function c1SaveCondition(){
  if(!c1Editing)return;
  $('c1ConditionError').textContent='';$('c1ConditionGood').textContent='';
  (async()=>{try{
    const sent=c1ToStored(c1ConditionTree);
    if(C1H.save){await C1H.save(sent);return;}
    const saved=await api('/c1/condition',{method:'PUT',body:JSON.stringify({enabled:true,tree:sent,versionNo:c1ConditionConfig?.versionNo,appetiteCheckEnabled:$('c1AppetiteCheckEnabled').checked,exclusionCheckEnabled:$('c1ExclusionCheckEnabled').checked})});
    // 服务端写回的条件应与提交的一致：运行中的服务若是旧版本（不认识 rootGroups / alias），保存会丢掉根条件组结构，这里明确报出而不是显示成功
    // 服务端回写的是 Node 实体序列化结果（空属性带 null），比较时忽略 null 和键顺序
    const sorted=value=>Array.isArray(value)?value.map(sorted):(value&&typeof value==='object')?Object.fromEntries(Object.keys(value).sort().filter(key=>value[key]!==null).map(key=>[key,sorted(value[key])])):value;
    const canon=node=>JSON.stringify(sorted(c1Normalize(JSON.parse(JSON.stringify(node)))));
    if(saved.conditionJson&&canon(JSON.parse(saved.conditionJson))!==canon(sent))throw Error('服务端保存的条件与提交的不一致（运行中的服务可能还是旧版本，不支持多个根条件组）。请重启服务后刷新页面再保存；本次保存的内容未正确生效，请先不要继续编辑。');
    c1ConditionConfig=saved;
    c1SetEditing(false);
    $('c1ConditionGood').textContent=`C1 全局准入条件已保存 · 版本 ${saved.versionNo}`;
    c1PreviewExpression();
  }catch(error){$('c1ConditionError').textContent=error.message;}})();
}

// ---------- 「添加函数」选择器 ----------

// 新加入条件的默认形态：参数取函数库给出的默认绑定，运算符取第一个可用项，期望值取该返回类型的默认值
// 集合类函数的参数没有默认路径：按来源顺序带出默认绑定（集合 ← 合作方有效排除客户集合，比较元素 ← 本笔交易 客户编号）
function c1FunctionDraft(fn){
  const bindings={...(fn.defaultArguments||{})};
  (fn.parameters||[]).forEach(p=>{if(c1UnboundMapping(p,bindings[p.code])&&!c1IsMapping(bindings[p.code]))bindings[p.code]=c1DefaultMapping(p);});
  return {operator:fn.operators[0],value:fn.defaultValue===undefined||fn.defaultValue===null?'':String(fn.defaultValue),arguments:bindings};
}
// 每个函数一份草稿（参数绑定 / 比较方式 / 期望值），打开选择器时按默认形态初始化
function c1InitFunctionDrafts(){c1FunctionCatalog?.functions.forEach(fn=>{c1FunctionDrafts[fn.functionCode]||=c1FunctionDraft(fn);});}
function c1OpenFunctionPicker(path){
  if(!c1AllowNewFunctions(c1RuleCode))return;
  const group=c1Node(path);
  if(group.children.length>=20){alert('每组最多20项');return;}
  c1FunctionTarget=path;c1FunctionDrafts={};c1FunctionResults={};
  $('c1FunctionPicker').classList.add('show');
  c1RenderFunctionSample();
  // 先用页面已加载的函数库数据立刻渲染；再读取一次最新数据（元数据中心停用 / 启用函数后不用刷新页面），有变化才重绘
  c1InitFunctionDrafts();c1RenderFunctionPicker();
  const shown=JSON.stringify(c1FunctionCatalog);
  c1LoadFunctionCatalog().then(()=>{if(JSON.stringify(c1FunctionCatalog)!==shown){c1InitFunctionDrafts();c1RenderFunctionPicker();c1RenderTree();}});
}
function c1CloseFunctionPicker(){$('c1FunctionPicker').classList.remove('show');c1FunctionTarget=null;}
function c1Draft(code,key,value){if(c1FunctionDrafts[code])c1FunctionDrafts[code][key]=value;}
function c1DraftArgument(code,argument,value){
  const draft=c1FunctionDrafts[code],p=c1Function(code)?.parameters.find(x=>x.code===argument);
  const mapping=c1Mapping(p,draft.arguments[argument])||(c1UnboundMapping(p,draft.arguments[argument])?c1DefaultMapping(p):null);
  draft.arguments={...draft.arguments,[argument]:mapping?{...mapping,fieldCode:value}:value};
}
function c1DraftArgumentSource(code,argument,source){
  const draft=c1FunctionDrafts[code],p=c1Function(code)?.parameters.find(x=>x.code===argument);
  draft.arguments={...draft.arguments,[argument]:{source,fieldCode:c1BindingOptions(p,source)[0]?.value||''}};
  c1RenderFunctionPicker();
}
function c1FunctionCard(fn){
  const code=fn.functionCode, draft=c1FunctionDrafts[code];
  return `<div class="c1-card" data-function="${esc(code)}">
    <div class="rowbetween"><h3>ƒ ${esc(fn.functionName)} <span class="muted">${esc(code)}</span></h3>${c1UsageBadge(fn.usagePolicy)}</div>
    <div class="muted">返回类型 ${esc(fn.returnType)} · 数据来源 ${esc(fn.dataSource||'—')}${fn.category?` · ${esc(fn.category)}`:''}</div>
    ${fn.description?`<p class="c1-desc">${esc(fn.description)}</p>`:''}
    ${fn.usagePolicy==='REQUIRED'?`<div class="notice">准入规则校验开启时必检：${esc(fn.requiredNote||'')} 命中相应规则时执行，与是否加入条件树无关；关闭开关后跳过准入规则校验。</div>`:''}
    <div class="c1-args">${c1ArgumentControls(fn,draft.arguments,argument=>`oninput="c1DraftArgument('${esc(code)}','${esc(argument)}',this.value)"`,null,{source:argument=>`c1DraftArgumentSource('${esc(code)}','${esc(argument)}',this.value)`})}</div>
    <div class="c1-args"><div class="c1-arg"><label>比较方式</label>${c1OperatorControl(fn,draft.operator,`c1Draft('${esc(code)}','operator',this.value)`)}</div><div class="c1-arg"><label>期望值</label>${c1ValueControl(fn,draft.value,`c1Draft('${esc(code)}','value',this.value)`)}</div></div>
    <div class="actions"><button type="button" class="btn tiny" onclick="c1AddFunction('${esc(code)}')">＋ 添加到条件</button><button type="button" class="btn secondary tiny" onclick="c1SimulateFunction('${esc(code)}')">▶ 用右侧模拟数据试算</button></div>
    <div class="c1-sim" id="c1Sim-${esc(code)}">${c1SimulationState(code)}</div>
  </div>`;
}
function c1RenderFunctionPicker(){
  if(!$('c1FunctionPicker').classList.contains('show'))return;
  const box=$('c1FunctionCards');
  if(!c1FunctionCatalog){box.innerHTML=`<div class="notice warn">函数库数据未加载${c1FunctionCatalogError?'：'+esc(c1FunctionCatalogError):''}。<button type="button" class="btn secondary tiny" onclick="c1OpenFunctionPicker(c1FunctionTarget||'')">重新加载</button></div>`;return;}
  if(!c1FunctionCatalog.functions.length){box.innerHTML='<div class="notice">函数库里没有可用于 C1 条件的函数：函数须已启用、适用规则含 C1，且后端实现已注册。请在元数据中心核对。</div>';return;}
  // 参数输入框的候选路径直接引用页面上的 #c1PathOptions，不在弹层里再放一份（避免重复 ID）
  box.innerHTML=c1FunctionCatalog.functions.map(c1FunctionCard).join('');
}
// 试算用右侧模拟面板的要素（客户、合作方、币种、国家、金额、首个流转类别）构造一次上下文
function c1FunctionSample(){
  return {providerCode:$('simProvider').value,clientId:$('simClient').value,paymentCurrency:$('simCurrency').value,beneficiaryBankCountry:$('simCountry').value,amountUsd:$('simAmount').value,flowCategory:c1Split($('simFlows').value)[0]||''};
}
// 选择器打开期间右侧面板被弹层遮住：把试算会取到的数据显示在选择器顶部，改数据需先关闭窗口
function c1RenderFunctionSample(){
  const s=c1FunctionSample();
  $('c1FunctionSample').textContent=`试算数据取自右侧「C1 规则模拟校验」面板当前填写的要素：客户 ${s.clientId||'—'} · 合作方 ${s.providerCode||'—'} · ${s.paymentCurrency||'—'} / ${s.beneficiaryBankCountry||'—'} / ${s.amountUsd||'—'} USD。要换数据请先关闭本窗口。`;
}
// 试算结果保存在选择器的状态里，卡片按状态渲染：函数库重载重绘卡片时，已显示的结果不会丢
async function c1SimulateFunction(code){
  const draft=c1FunctionDrafts[code], results=c1FunctionResults;
  if(!draft)return;
  const show=()=>{const box=$('c1Sim-'+code);if(box)box.innerHTML=c1SimulationState(code);};
  results[code]={pending:true};show();
  try{
    const result=await api('/function-metadata/'+encodeURIComponent(code)+'/simulate',{method:'POST',body:JSON.stringify({arguments:draft.arguments,operator:draft.operator,value:draft.value,sample:c1FunctionSample()})});
    results[code]={result};
  }catch(error){results[code]={error:error.message};}
  // 选择器已关闭或重新打开时（状态对象已被替换）丢弃这次的结果
  if(c1FunctionResults===results)show();
}
// 试算结果框的内容：进行中 / 参数不合法 / 执行结果
function c1SimulationState(code){
  const r=c1FunctionResults[code];
  return !r?'':r.pending?'<div class="notice">试算中…</div>':r.error?`<div class="err">参数不合法，未执行：${esc(r.error)}</div>`:c1SimulationHtml(r.result);
}
// 试算结果：条件结果、表达式、每个参数的实际入参与所用绑定、返回值、命中记录、数据来源、耗时、异常。
// 卡片较窄，逐行展示（标签 + 内容），不用宽表
function c1SimulationHtml(r){
  const names=Object.keys(r.arguments||{});
  const row=(label,value)=>`<div class="c1-kvrow"><span class="muted">${label}</span> <div>${value}</div></div>`;
  return `<div class="c1-simbox ${r.error?'bad':r.matched?'hit':''}">
    ${row('条件结果',r.matched===null||r.matched===undefined?'无法判断（函数执行失败）':r.matched?'✓ 命中 · 条件成立':'✕ 未命中 · 条件不成立')}
    ${row('表达式',`<span class="code" style="padding:6px 8px">${esc(r.expression)}</span>`)}
    ${names.length?names.map(k=>row(esc(k),`<b>${esc(c1Show(r.arguments[k]))}</b> <span class="muted">绑定 ${esc(r.bindings?.[k]||'—')}</span>`)).join(''):row('入参','（无参数）')}
    ${row('返回值',`<b>${esc(c1Show(r.value))}</b>`)}
    ${row('命中记录',r.recordId?'#'+esc(r.recordId):'—')}
    ${row('数据来源',`${esc(r.dataSource||'—')} · <b>耗时</b> ${esc(r.durationMs)} ms`)}
    ${r.error?`<div class="err">异常：${esc(r.error)}</div>`:''}
  </div>`;
}
function c1AddFunction(code){
  const draft=c1FunctionDrafts[code];
  if(!draft||c1FunctionTarget===null||!c1AllowNewFunctions(c1RuleCode))return;
  c1Node(c1FunctionTarget).children.push({type:'FUNCTION',functionCode:code,arguments:{...draft.arguments},operator:draft.operator,value:draft.value});
  c1CloseFunctionPicker();c1RenderTree();
}
// C1 模拟校验结果里的函数调用记录：系统必检、条件节点、函数绑定字段都在这里，含入参、返回值、命中记录、数据来源、耗时、是否复用、异常。
// 右侧面板较窄，每次调用用一个紧凑的条目展示（与「校验过程」的条目一致），不用宽表；data-* 为原始值
function c1FunctionCallsHtml(calls){
  if(!calls?.length)return '';
  const rows=calls.map(c=>{
    const args=Object.entries(c.arguments||{}).map(([k,v])=>`<div>${esc(k)}=${esc(c1Show(v))}</div>`).join('');
    const row=(label,value)=>`<div class="c1-kvrow"><span class="muted">${label}</span> <div>${value}</div></div>`;
    return `<div class="trace c1-call${c.error?' bad':''}" data-function="${esc(c.functionCode)}" data-value="${esc(c1Show(c.value))}" data-record="${esc(c.recordId??'')}" data-cached="${c.cached?'true':'false'}">${c.cached?'<span class="c1-badge">复用</span>':'<span class="badge pass">执行</span>'}<b style="margin-left:8px">${esc(c.functionCode)}</b>
      ${row('入参',args||'—')}
      ${row('返回值',`<b>${esc(c1Show(c.value))}</b>`)}
      ${row('命中记录',c.recordId?'#'+esc(c.recordId):'—')}
      ${row('数据来源',esc(c.dataSource||'—'))}
      ${row('耗时',c.cached?'—（复用本次判定内同一查询的结果）':esc(c.durationMs)+' ms')}
      ${c.error?`<div class="err">异常：${esc(c.error)}</div>`:''}</div>`;
  });
  return `<h2 style="margin:15px 0 4px">函数调用</h2>${rows.join('')}`;
}
