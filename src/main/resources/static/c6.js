'use strict';
// C6 交易限额规则页面：条件树编辑器复用 c1-conditions.js（通过 window.C1_EDITOR_HOOKS 注入 C6 的差异：字段范围、根组的适用范围、
// 保存 / 校验接口），本文件只负责 C6 特有的部分：规则属性（适用范围）、草稿 / 发布 / 迁移、历史版本、审计、模拟试算。
const $ = id => document.getElementById(id), esc = v => String(v ?? '—').replace(/[&<>"']/g, c => ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'}[c]));
let providers = [], fieldDefs = [];
async function api(path, options = {}) {
    const r = await fetch('/api' + path, {...options, headers: {'Content-Type': 'application/json'}});
    const data = await r.json();
    if (!r.ok) throw Error(data.error || data.message || `HTTP ${r.status}`);
    return data;
}
const state = {view: null, tab: 'rules'};
const TABS = {rules: 'tabRules', history: 'tabHistory', audit: 'tabAudit', sim: 'tabSim'};

// ---------- 常量 ----------
// 原因码：本笔金额（新字段 transactionAmountUsd / 旧字段 amountUsd）→ 单笔限额；旧派生字段 → 每日限额；加法条件「当日累计 + 本笔金额」→ 每日限额
const MANDATORY = {amountUsd: 'LIMIT_PER_PAYMENT', transactionAmountUsd: 'LIMIT_PER_PAYMENT', providerProjectedDailyUsedUsd: 'LIMIT_DAILY'};
const C6_FIELDS = Object.keys(MANDATORY).concat(['providerTodayUsedUsd']);
const TODAY = 'providerTodayUsedUsd', TXN_AMOUNT = 'transactionAmountUsd';
// 加法条件的左操作数（受控结构：只能是 EXPRESSION / ADD / 两个 FIELD 操作数，页面不提交任何表达式文本）
const isAdd = node => node?.leftOperand?.operation === 'ADD';
const addLeaf = (fieldA, fieldB, value, code) => ({...leaf(fieldA, value, code),
    leftOperand: {source: 'EXPRESSION', operation: 'ADD', operands: [{source: 'FIELD', fieldCode: fieldA}, {source: 'FIELD', fieldCode: fieldB}]}});
function setAdd(node, on) {
    if (!on) { delete node.leftOperand; return; }
    const b = C6_FIELDS.find(x => x !== node.field && x !== 'providerProjectedDailyUsedUsd') || TXN_AMOUNT;
    node.leftOperand = {source: 'EXPRESSION', operation: 'ADD', operands: [{source: 'FIELD', fieldCode: node.field}, {source: 'FIELD', fieldCode: b}]};
    node.operator = 'LTE';
}
// 加法模式下的可选字段：仅数值类型（元数据中心 DECIMAL / INTEGER）
const numericFields = fields => fields.filter(f => f.dataType === 'DECIMAL' || f.dataType === 'INTEGER');
function c6SetMode(path, mode) { setAdd(c1Node(path), mode === 'ADD'); c1RenderTree(); }
function c6SetOperand(path, index, code) {
    const node = c1Node(path), operands = node.leftOperand.operands;
    if (index === 0) { node.field = code; operands[0].fieldCode = code; } else operands[1].fieldCode = code;
    c1RenderTree();
}
const CURRENCIES = ['USD', 'HKD', 'CNY', 'CNH', 'AUD', 'SGD', 'KRW', 'EUR', 'GBP', 'JPY'];
const CHARGES = ['OUR', 'SHA', 'BEN'];
const dt = v => !v ? '—' : String(v).replace('T', ' ').replace(/\.\d+$/, '');
const money = v => v == null ? '—' : Number(v).toLocaleString('en-US', {maximumFractionDigits: 4});
const upper = v => String(v || '').trim().toUpperCase();

// ---------- 规则属性 ----------
const newRuleId = () => 'C6-R-' + crypto.randomUUID().replace(/-/g, '').slice(0, 12).toUpperCase();
const leaf = (field, value, code) => ({type: 'FIELD', field, operator: 'LTE', value, failureCode: code});
const emptyScope = () => ({providers: [], currency: 'ALL', country: 'ALL', region: 'ALL', bics: [], charges: []});
function newRoot() {
    return {type: 'GROUP', logic: 'AND', alias: '', ruleId: newRuleId(), enabled: true, scope: emptyScope(),
        children: [leaf(TXN_AMOUNT, '0', 'LIMIT_PER_PAYMENT'), addLeaf(TODAY, TXN_AMOUNT, '0', 'LIMIT_DAILY')]};
}
function ensureRoot(root) {
    const s = root.scope || (root.scope = emptyScope());
    s.providers ||= []; s.bics ||= []; s.charges ||= [];
    s.currency ||= 'ALL'; s.country ||= 'ALL'; s.region ||= 'ALL';
    root.ruleId ||= newRuleId();
    if (root.enabled === undefined) root.enabled = true;
    return root;
}
// 与服务端一致的匹配精度：精确地区 8、精确国家 4、指定 BIC 2、精确币种 1
const specificity = s => (s.region !== 'ALL' ? 8 : 0) + (s.country !== 'ALL' ? 4 : 0) + (s.bics.length ? 2 : 0) + (s.currency !== 'ALL' ? 1 : 0);
// 提交前统一：限额字段使用相应原因码，其它条件使用 LIMIT_CONDITION；范围编码大写
function normalize(tree) {
    const copy = JSON.parse(JSON.stringify(tree));
    const walk = node => {
        if (Array.isArray(node.children)) node.children.forEach(walk);
        else if (node.type !== 'FUNCTION' && !node.functionCode) node.failureCode = isAdd(node) ? 'LIMIT_DAILY' : (MANDATORY[node.field] || 'LIMIT_CONDITION');
    };
    copy.children.forEach(root => {
        ensureRoot(root);
        walk(root);
        const s = root.scope;
        s.currency = upper(s.currency) || 'ALL'; s.country = upper(s.country) || 'ALL'; s.region = upper(s.region) || 'ALL';
        s.bics = s.bics.map(upper).filter(Boolean); s.charges = s.charges.map(upper).filter(Boolean);
        root.alias = (root.alias || '').trim();
    });
    return copy;
}
const currentTree = () => normalize(c1ToStored(c1ConditionTree));
const operator = () => {
    const who = $('c6Operator').value.trim();
    if (!who) throw Error('请先填写操作人（保存 / 发布必填）');
    return who;
};

// ---------- 复用 C1 编辑器的钩子 ----------
window.C1_EDITOR_HOOKS = {
    ruleCode: 'C6', ruleName: 'C6 限额规则', rootLabel: '限额规则', maxRoots: 50,
    allowNewFunctions: false, skipFunctionCatalog: true, hideScopeGroup: true, alwaysRootGroups: true, sectionId: 'conditionView',
    fieldFilter: f => C6_FIELDS.includes(f.fieldCode),
    defaultLeaf: () => leaf(TXN_AMOUNT, '0', 'LIMIT_CONDITION'),
    // 条件左侧：模式（普通字段 / 加法计算）+ 字段 A [+ 字段 B]；字段都来自元数据中心，加法只列数值字段
    leafLeft: (node, path, fields) => {
        const numeric = numericFields(fields);
        if (isAdd(node) && !numeric.some(f => f.fieldCode === node.field)) { delete node.leftOperand; c1Notices.push(`字段 ${node.field} 不是数值字段，已退出加法计算模式，请核对`); }
        const add = isAdd(node);
        const sel = (label, list, value, action) => `<select class="c6-op" aria-label="${label}" title="${label}" onchange="${action}">${list.map(x => `<option value="${esc(x.fieldCode)}" ${x.fieldCode === value ? 'selected' : ''}>${esc(c1FieldLabel(x))}</option>`).join('')}</select>`;
        const mode = `<select class="c6-mode" aria-label="条件左侧模式" title="普通字段比较 / 两个元数据字段相加后比较" onchange="c6SetMode('${path}',this.value)"><option value="FIELD" ${add ? '' : 'selected'}>字段</option><option value="ADD" ${add ? 'selected' : ''}>加法计算</option></select>`;
        if (!add) return mode + `<select aria-label="条件字段" onchange="c1Change('${path}','field',this.value)">${fields.map(x => `<option value="${esc(x.fieldCode)}" ${x.fieldCode === node.field ? 'selected' : ''}>${esc(c1FieldLabel(x))}</option>`).join('')}</select>`;
        const b = node.leftOperand.operands[1].fieldCode;
        const bList = numeric.some(x => x.fieldCode === b) ? numeric : numeric.concat([{fieldCode: b, fieldName: b + '（已不可用）', dataType: 'DECIMAL'}]);
        return mode + sel('字段 A', numeric, node.field, `c6SetOperand('${path}',0,this.value)`) + `<span class="c6-plus" title="字段 A + 字段 B（BigDecimal 相加后与限额比较）">+</span>` + sel('字段 B', bList.filter(x => x.fieldCode !== node.field), b, `c6SetOperand('${path}',1,this.value)`);
    },
    compileUrl: '/c6/rules/compile', compileBody: tree => normalize(tree),
    compileText: out => c1ExpressionText(out) + (out.ok ? '' : `\n⚠ 发布前检查未通过：\n- ${(out.errors || []).join('\n- ')}`),
    load: async () => {
        const [list, view] = await Promise.all([api('/providers'), api('/c6/rules')]);
        providers = list; state.view = view;
        c1ConditionConfig = {versionNo: view.draft?.version};
        renderStatus(); renderHistory(); fillSimForm();
    },
    savedTree: () => {
        const t = state.view?.draft?.tree;
        if (t && Array.isArray(t.children) && t.children.length) return JSON.parse(JSON.stringify(t));
        return {rootGroups: true, children: [newRoot()]};
    },
    save: async sent => {
        const body = {tree: normalize(sent), expectedDraftVersion: state.view.draft?.version, operator: operator()};
        state.view = await api('/c6/rules/draft', {method: 'PUT', body: JSON.stringify(body)});
        c1ConditionConfig = {versionNo: state.view.draft?.version};
        c1RestoreSaved(); c1SetEditing(false);
        renderStatus(); renderHistory();
        $('c1ConditionGood').textContent = `C6 限额规则草稿已保存 · 草稿 v${state.view.draft.version}（草稿不参与执行，发布后生效）`;
        c1PreviewExpression();
    },
    onRootAdded: root => Object.assign(root, newRoot()),
    onRootCopied: copy => { copy.ruleId = newRuleId(); delete copy.source; },
    rootHeadExtra: (root, index) => {
        ensureRoot(root);
        const s = root.scope, src = root.source?.type === 'REACH' ? `<span class="badge pending" title="由旧 C3 覆盖行 #${root.source.reachIndex} 迁移生成，发布后旧限额不再使用">迁移自覆盖行 #${root.source.reachIndex}</span>` : '';
        const options = (list, current, all) => (all ? `<option value="ALL" ${current === 'ALL' ? 'selected' : ''}>ALL（不限）</option>` : '') + [...new Set(list.concat([current]).filter(x => x && x !== 'ALL'))].sort().map(x => `<option value="${esc(x)}" ${x === current ? 'selected' : ''}>${esc(x)}</option>`).join('');
        return `<label class="c6-enabled" title="停用的规则不参与匹配（相当于没有这条限额）"><input type="checkbox" ${root.enabled !== false ? 'checked' : ''} onchange="c6SetRoot(${index},'enabled',this.checked)"> 启用</label><span class="mono c6-ruleid" title="规则 ID（稳定，迁移规则与旧覆盖行一一对应）">${esc(root.ruleId)}</span>${src}
      <div class="c6-scope"><div class="c6-scope-title">适用范围 <span class="badge pending" id="c6Spec-${index}" title="精确地区 8 ＞ 精确国家 4 ＞ 指定 BIC 2 ＞ 精确币种 1；同精度且范围重叠的两条启用规则不能同时发布">精度 ${specificity(s)}</span><span class="muted" id="c6ScopeNote-${index}">${s.providers.length ? '' : '全部合作方'}</span></div>
        <div class="c6-scope-grid">
          <div class="c6-sc"><label>适用合作方（可多选）</label><input class="c6-provsearch" aria-label="搜索合作方" placeholder="搜索合作方编码 / 名称…" oninput="c6FilterProviders(this)"><div class="c6-provlist">${providers.map(p => `<label><input type="checkbox" value="${esc(p.code)}" ${s.providers.includes(p.code) ? 'checked' : ''} onchange="c6ToggleProvider(${index},'${esc(p.code)}',this.checked)"> ${esc(p.code)} · ${esc(p.name)}</label>`).join('')}</div></div>
          <div class="c6-sc"><label>交易币种</label><select aria-label="交易币种" onchange="c6SetScope(${index},'currency',this.value)">${options(CURRENCIES, s.currency, true)}</select></div>
          <div class="c6-sc"><label>受益行国家</label><input aria-label="受益行国家" list="c6Countries" value="${esc(s.country === 'ALL' ? '' : s.country)}" placeholder="ALL 或两位国家码，如 CN" onchange="c6SetScope(${index},'country',this.value)"></div>
          <div class="c6-sc"><label>受益人地区</label><input aria-label="受益人地区" value="${esc(s.region === 'ALL' ? '' : s.region)}" placeholder="ALL 或 ISO 3166-2，如 CN-GD" onchange="c6SetScope(${index},'region',this.value)"></div>
          <div class="c6-sc"><label>银行 BIC8 范围（逗号分隔，空 = 任意银行）</label><input aria-label="银行 BIC 范围" value="${esc(s.bics.join(','))}" placeholder="CHASUS33, ICBKCNBJ" onchange="c6SetScope(${index},'bics',this.value)"></div>
          <div class="c6-sc"><label>扣费方式（不选 = 任意）</label>${CHARGES.map(c => `<label class="c6-charge"><input type="checkbox" ${s.charges.includes(c) ? 'checked' : ''} onchange="c6SetCharge(${index},'${c}',this.checked)"> ${c}</label>`).join('')}</div>
        </div></div>`;
    },
    leafExtra: node => isAdd(node)
        ? `<span class="c6-mandatory" title="每日限额：合作方当日累计 + 本笔金额 ≤ 限额（当日累计不含本笔，不会重复相加）">LIMIT_DAILY</span>`
        : MANDATORY[node.field]
        ? `<span class="c6-mandatory" title="可选限额条件；仅当整棵条件树不匹配时返回原因码">${MANDATORY[node.field]}</span>`
        : `<span class="c6-extra" title="附加条件不通过时的原因码">LIMIT_CONDITION</span>`
};
const rootAt = index => ensureRoot(c1Roots()[index]);
function c6ScopeBadge(index) {
    const root = rootAt(index), badge = $(`c6Spec-${index}`), note = $(`c6ScopeNote-${index}`);
    if (badge) badge.textContent = `精度 ${specificity(root.scope)}`;
    if (note) note.textContent = root.scope.providers.length ? '' : '全部合作方';
}
function c6SetRoot(index, key, value) { rootAt(index)[key] = value; c1InvalidateExpression(); }
function c6SetScope(index, key, value) {
    const s = rootAt(index).scope;
    if (key === 'bics') s.bics = String(value).split(',').map(upper).filter(Boolean);
    else s[key] = upper(value) || 'ALL';
    c6ScopeBadge(index); c1InvalidateExpression();
}
function c6ToggleProvider(index, code, on) {
    const s = rootAt(index).scope, set = new Set(s.providers);
    on ? set.add(code) : set.delete(code);
    s.providers = [...set]; c6ScopeBadge(index); c1InvalidateExpression();
}
function c6SetCharge(index, charge, on) {
    const s = rootAt(index).scope, set = new Set(s.charges);
    on ? set.add(charge) : set.delete(charge);
    s.charges = [...set]; c1InvalidateExpression();
}
function c6FilterProviders(input) {
    const q = input.value.trim().toLowerCase(), box = input.nextElementSibling;
    box.querySelectorAll('label').forEach(l => { l.hidden = q && !l.textContent.toLowerCase().includes(q); });
}

// ---------- 状态条 ----------
function renderStatus() {
    const v = state.view, box = $('c6Status'), mig = $('c6Migration');
    if (!v) return;
    const d = v.draft, p = v.published;
    box.innerHTML = `<span class="kv">规则类型 <b>${esc(v.ruleType)}</b>（过滤器，不计分）</span>
      <span class="kv">草稿 <b>${d ? `v${d.version} · ${d.rules.rules.length} 条规则` : '无'}</b>${d ? ` ${d.migrated ? '<span class="badge pending">迁移生成，尚未人工修改</span>' : '<span class="badge pass">人工维护</span>'} · ${esc(d.updatedBy || '—')} · ${dt(d.updatedAt)}` : ''}</span>
      <span class="kv">已发布 <b>${p ? `v${p.version} · ${p.rules.rules.length} 条规则` : '尚无'}</b>${p ? ` · 生效 ${dt(p.effectiveFrom)}${v.publishedAhead ? '（<span class="badge pending">未到生效时间</span>）' : ''} · ${esc(p.publishedBy)}` : ''}</span>
      <span class="kv">草稿与已发布 <b>${p ? (v.draftChanged ? '<span class="badge pending">有差异，待发布</span>' : '<span class="badge pass">一致</span>') : '<span class="badge fail">未发布</span>'}</b></span>
      <span class="kv">路由引擎当前使用 <b>${p && !v.publishedAhead ? `已发布的 C6 规则 v${p.version}` : '旧覆盖行限额（C3 覆盖行上的单笔 / 每日限额）'}</b></span>`;
    const m = v.migration || {};
    const status = m.published ? 'C6 限额规则已发布：路由只用已发布的 C6 规则，旧覆盖行上的限额不再参与判定（数据保留，仅供追溯）。'
        : m.draftMigrated ? `启动时已从旧覆盖行迁出 ${m.draftRules} 条限额规则到草稿（旧覆盖行里共 ${m.legacyReachLimits} 条带限额）。请核对后「发布为新版本」；发布前路由仍按旧覆盖行限额判定。`
        : m.draftRules ? '草稿为人工维护。' : '尚无草稿：请在下方直接配置限额规则并保存草稿。';
    mig.innerHTML = `<b>迁移状态：</b>${esc(status)}`;
}

// ---------- 操作 ----------
async function c6RefreshAll() {
    try {
        state.view = await api('/c6/rules');
        c1ConditionConfig = {versionNo: state.view.draft?.version};
        if (!c1Editing) { c1RestoreSaved(); c1SetEditing(false); c1PreviewExpression(); }
        renderStatus(); renderHistory(); $('pageError').textContent = '';
    } catch (e) { $('pageError').textContent = e.message; }
}
async function c6Check() {
    const box = $('c6CheckErrors');
    box.innerHTML = '';
    try {
        const r = await api('/c6/rules/check', {method: 'POST', body: JSON.stringify(currentTree())});
        if (r.ok) { $('c1ConditionGood').textContent = `发布前检查通过：${r.rules.length} 条限额规则，启用规则之间没有同精度重叠。`; return; }
        $('c1ConditionGood').textContent = '';
        box.innerHTML = `<li><b>发布前检查未通过（${r.errors.length} 项），修正后才能发布：</b></li>` + r.errors.map(e => `<li>${esc(e)}</li>`).join('');
        box.scrollIntoView({block: 'nearest'});
    } catch (e) { $('c1ConditionError').textContent = e.message; }
}
async function c6Publish() {
    $('pageError').textContent = '';
    try {
        const who = operator();
        if (c1Editing || c1IsDirty()) throw Error('条件有尚未保存的修改：请先「保存草稿」（或「取消」），再发布。');
        const draft = state.view.draft;
        if (!draft) throw Error('没有草稿，不能发布。');
        const check = await api('/c6/rules/check', {method: 'POST', body: JSON.stringify(normalize(draft.tree))});
        if (!check.ok) throw Error('发布前检查未通过：\n- ' + check.errors.join('\n- '));
        const raw = $('c6EffectiveFrom').value, effectiveFrom = raw ? raw.length === 16 ? raw + ':00' : raw : null;
        const next = (state.view.published?.version || 0) + 1;
        if (!confirm(`发布 C6 限额规则 v${next}？\n\n· 生效时间：${effectiveFrom ? effectiveFrom.replace('T', ' ') + ' HKT' : '立即'}；\n· 发布后路由引擎立即改用已发布的 C6 规则（共 ${draft.rules.rules.length} 条），旧覆盖行限额不再参与判定；\n· 已发布版本只增不改，修改须发布新版本。`)) return;
        const published = await api('/c6/rules/publish', {method: 'POST', body: JSON.stringify({expectedDraftVersion: draft.version, operator: who, note: $('c6Note').value.trim() || null, effectiveFrom})});
        state.view = await api('/c6/rules');
        c1ConditionConfig = {versionNo: state.view.draft?.version};
        renderStatus(); renderHistory();
        $('c1ConditionGood').textContent = `已发布 v${published.version}，生效 ${dt(published.effectiveFrom)} · ${published.rules.rules.length} 条限额规则`;
        $('c6Note').value = ''; $('c6EffectiveFrom').value = '';
        c6ShowTab('history'); c6ShowVersion(published.version);
    } catch (e) { $('pageError').textContent = e.message; }
}

// ---------- 历史版本 ----------
const scopeText = s => [s.currency, s.country, s.region, s.bics?.length ? 'BIC ' + s.bics.join('/') : 'BIC ALL', s.charges?.length ? s.charges.join('/') : '扣费 ALL'].join(' / ');
function renderHistory() {
    const v = state.view;
    if (!v) return;
    $('c6HistoryRows').innerHTML = (v.history || []).map(h => `<tr><td><b>v${h.version}</b>${h.version === v.published?.version ? ' <span class="badge pass">最新</span>' : ''}</td><td>${dt(h.effectiveFrom)}</td><td>${dt(h.publishedAt)}</td><td>${esc(h.publishedBy)}</td><td>${esc(h.note)}</td><td>${h.rules.length}</td><td><a onclick="c6ShowVersion(${h.version})">查看</a></td></tr>`).join('') || '<tr><td colspan="7">尚未发布任何版本：路由引擎仍按旧覆盖行限额判定。</td></tr>';
}
async function c6HistoryTabShown() {
    try { state.view = await api('/c6/rules'); renderStatus(); renderHistory(); } catch (e) { $('pageError').textContent = e.message; }
}
async function c6ShowVersion(version) {
    try {
        const p = await api(`/c6/rules/versions/${version}`);
        $('c6VersionDetail').innerHTML = `<h2 style="margin:18px 0 8px">v${p.version} · ${p.rules.rules.length} 条限额规则 <span class="muted">生效 ${dt(p.effectiveFrom)} · 发布 ${dt(p.publishedAt)} · ${esc(p.publishedBy)}${p.note ? ' · ' + esc(p.note) : ''}</span></h2>
          <div class="tablewrap"><table><thead><tr><th>规则 ID</th><th>名称</th><th>状态</th><th>适用合作方</th><th>范围</th><th>单笔限额 USD</th><th>每日限额 USD</th><th>表达式</th></tr></thead><tbody>${(p.summary || []).map(r => `<tr><td class="mono">${esc(r.ruleId)}</td><td>${esc(r.name)}${r.sourceType === 'REACH' ? ` <span class="badge pending">迁移自 #${r.sourceReachIndex}</span>` : ''}</td><td>${r.enabled ? '<span class="badge pass">启用</span>' : '<span class="badge fail">停用</span>'}</td><td>${r.scope.providers.map(esc).join(', ')}</td><td>${esc(scopeText(r.scope))}</td><td>${money(r.perPaymentUsd)}</td><td>${money(r.dailyUsd)}</td><td class="code" style="white-space:normal">${esc(r.expression)}</td></tr>`).join('')}</tbody></table></div>
          <div class="notice">回放历史决策时按决策时间取「生效时间不晚于它」的最高版本；模拟试算里指定版本即可按该版本回放。</div>`;
    } catch (e) { $('pageError').textContent = e.message; }
}

// ---------- 操作审计 ----------
async function c6AuditTabShown() {
    try {
        const rows = await api('/c6/rules/audit');
        const ops = {MIGRATE: '迁移旧限额', SAVE_DRAFT: '保存草稿', PUBLISH: '发布版本'};
        const brief = text => { if (!text) return '—'; try { const o = JSON.parse(text); return o.rules ? `${o.rules.length} 条规则：` + o.rules.slice(0, 6).map(r => r.ruleId || r.name).join('、') + (o.rules.length > 6 ? ' …' : '') : esc(text.slice(0, 120)); } catch (_) { return esc(text.slice(0, 120)); } };
        $('c6AuditRows').innerHTML = rows.map(a => `<tr><td>${dt(a.operatedAt)}</td><td><b>${esc(ops[a.operation] || a.operation)}</b></td><td>${esc(a.operatorName)}</td><td>${brief(a.beforeJson)}</td><td>${brief(a.afterJson)}</td></tr>`).join('') || '<tr><td colspan="5">暂无审计记录。</td></tr>';
    } catch (e) { $('pageError').textContent = e.message; }
}

// ---------- 页签 ----------
function c6ShowTab(name) {
    if (!TABS[name]) return;
    state.tab = name;
    document.querySelectorAll('[data-tab]').forEach(b => b.classList.toggle('sel', b.dataset.tab === name));
    Object.keys(TABS).forEach(tab => $(TABS[tab]).classList.toggle('hidden', tab !== name));
    if (name === 'history') c6HistoryTabShown();
    if (name === 'audit') c6AuditTabShown();
}
document.querySelectorAll('[data-tab]').forEach(b => b.onclick = () => c6ShowTab(b.dataset.tab));

// ---------- 模拟试算 ----------
function fillSimForm() {
    $('simProvider').innerHTML = providers.map(p => `<option value="${esc(p.code)}">${esc(p.code)} · ${esc(p.name)}</option>`).join('');
    $('simCurrency').innerHTML = CURRENCIES.map(c => `<option value="${c}">${c}</option>`).join('');
}
const badge = (ok, text) => `<span class="badge ${ok ? 'pass' : 'fail'}">${esc(text)}</span>`;
function renderSimulation(r, input) {
    const o = r.outcome, pass = r.status === 'PASS';
    const scope = o?.scope ? `${o.scope.providers.join(', ')} · ${scopeText(o.scope)}` : '—';
    // 加法条件：字段列显示「A + B」，并单独列出两个字段的原始取值；普通条件操作数列为空
    const operandText = c => (c.operands || []).length ? c.operands.map(x => `${esc(x.label || x.fieldCode)} = ${money(x.value)}`).join('<br>') : '—';
    const fieldText = c => (c.operands || []).length ? `<span class="mono">${esc(c.operands[0].fieldCode)}</span> + <span class="mono">${esc(c.operands[1].fieldCode)}</span>` : `<span class="mono">${esc(c.field)}</span>`;
    const conditions = (o?.conditions || []).map(c => `<tr><td class="mono">${esc(c.path)}</td><td>${fieldText(c)}</td><td>${esc(c.operator || '=')}</td><td>${money(c.value)}</td><td>${operandText(c)}</td><td>${money(c.actual)}</td><td>${badge(c.passed, c.passed ? '成立' : '不成立')}</td><td class="mono">${esc(c.failureCode)}</td></tr>`).join('');
    const rows = [
        ['结果', badge(pass, r.status) + (pass ? ' 条件树匹配，候选保留进入后续校验与排序' : ' 该候选将被 C6 剔除')],
        ['原因码', r.reasons.map(x => `<span class="mono">${esc(x)}</span>`).join('、')],
        ['命中规则', o?.ruleId ? `<span class="mono">${esc(o.ruleId)}</span> · ${esc(o.ruleName)} <span class="muted">来源：${input.sourceLabel}</span>` : '—'],
        ['规则适用范围', scope],
        ['版本', o?.ruleVersion != null ? `v${o.ruleVersion}` : '—'],
        ['本笔金额', `${money(o?.amountUsd)} USD${input.currency !== 'USD' ? ` <span class="muted">（${esc(input.currency)} ${money(input.amount)} 按路由配置汇率折算）</span>` : ''}`],
        ['单笔限额', o?.perPaymentLimitUsd != null ? `${money(o.perPaymentLimitUsd)} USD · ${money(o.amountUsd)} ≤ ${money(o.perPaymentLimitUsd)} ${badge(o.amountUsd <= o.perPaymentLimitUsd, 'LIMIT_PER_PAYMENT')}` : '—'],
        ['当日累计', o?.todayUsedUsd != null ? `${money(o.todayUsedUsd)} USD <span class="muted">${r.todayUsedSimulated ? '（模拟值）' : `· ${o.usage?.transactionCount ?? 0} 笔`}</span>` : '—'],
        ['预计累计', o?.projectedDailyUsd != null ? `${money(o.projectedDailyUsd)} USD = ${money(o.todayUsedUsd)} ＋ ${money(o.amountUsd)}` : '—'],
        ['每日限额', o?.dailyLimitUsd != null ? `${money(o.dailyLimitUsd)} USD · ${money(o.projectedDailyUsd)} ≤ ${money(o.dailyLimitUsd)} ${badge(o.projectedDailyUsd <= o.dailyLimitUsd, 'LIMIT_DAILY')}` : '—']
    ];
    return `<div class="verdict ${pass ? '' : 'fail'}"><span>C6 结果</span><b>${esc(r.status)}</b><small>${esc(o?.note || r.note || '')}</small></div>
      <div class="panel" style="margin-bottom:12px"><dl class="kvlist">${rows.map(([k, v]) => `<dt>${k}</dt><dd>${v}</dd>`).join('')}</dl></div>
      <h2>逐条件结果</h2><div class="tablewrap"><table><thead><tr><th>路径</th><th>字段</th><th>比较</th><th>条件值</th><th>操作数原始值</th><th>实际值</th><th>结果</th><th>原因码</th></tr></thead><tbody>${conditions || '<tr><td colspan="8">没有选中规则，未执行条件。</td></tr>'}</tbody></table></div>
      <div class="notice"><b>统计来源：</b>${esc(r.todayUsedSource || '—')}<br><b>版本：</b>${r.version != null ? `v${r.version}` : '—'} · 生效 ${dt(r.effectiveFrom)}<br><b>说明：</b>${esc(r.note)}</div>`;
}
$('simForm').onsubmit = async e => {
    e.preventDefault();
    $('simulate').disabled = true;
    const box = $('simResult');
    const currency = $('simCurrency').value, amount = $('simAmount').value, amountUsd = $('simAmountUsd').value, at = $('simAt').value;
    const req = {
        providerCode: $('simProvider').value, paymentCurrency: currency,
        amount: amount === '' ? null : amount, amountUsd: amountUsd === '' ? null : amountUsd,
        beneficiaryBankCountry: upper($('simCountry').value) || null, beneficiaryRegion: upper($('simRegion').value) || null,
        beneficiaryBankBic: upper($('simBic').value) || null, chargeOption: $('simCharge').value,
        todayUsedUsd: $('simToday').value === '' ? null : $('simToday').value,
        at: at ? (at.length === 16 ? at + ':00' : at) + '+08:00' : null,   // 页面时间一律按香港时间上送
        version: $('simVersion').value === '' ? null : Number($('simVersion').value)
    };
    try {
        const r = await api('/c6/rules/simulate', {method: 'POST', body: JSON.stringify(req)});
        box.className = '';
        box.innerHTML = renderSimulation(r, {currency, amount, sourceLabel: r.todayUsedSimulated ? '模拟输入（未写入台账、不预占额度）' : '路由决策台账'});
    } catch (err) { box.className = 'err'; box.innerHTML = err.message; }
    finally { $('simulate').disabled = false; }
};
document.querySelectorAll('[data-sample]').forEach(b => b.onclick = () => {
    $('simCurrency').value = 'USD'; $('simCountry').value = 'US'; $('simRegion').value = ''; $('simBic').value = 'CHASUS33'; $('simCharge').value = 'SHA';
    $('simToday').value = ''; $('simAt').value = ''; $('simVersion').value = ''; $('simAmountUsd').value = '';
    const set = (p, amount, extra = {}) => { $('simProvider').value = p; $('simAmount').value = amount; Object.entries(extra).forEach(([k, v]) => $(k).value = v); };
    if (b.dataset.sample === 'pass') set('PROV-T1', 10000);
    else if (b.dataset.sample === 'per') set('PROV-T1', 3000000);
    else if (b.dataset.sample === 'daily') set('PROV-W', 100000, {simToday: 9950000});
    else if (b.dataset.sample === 'missing') set('PROV-GD', 1000, {simCountry: 'CN', simRegion: 'CN-ZJ', simBic: 'ICBKCNBJBJA'});
    else set('PROV-GD', 2000000, {simCountry: 'CN', simRegion: 'CN-GD', simBic: 'ICBKCNBJBJA'});
});

// ---------- 启动：由 C1 编辑器统一加载字段库 → C6 配置 → 条件树 ----------
window.addEventListener('DOMContentLoaded', () => c1LoadConditionRules());
