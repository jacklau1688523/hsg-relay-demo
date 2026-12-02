'use strict';
const embeddedRegulatoryEditor = new URLSearchParams(location.search).get('embedded') === '1' && window.parent !== window;
if (embeddedRegulatoryEditor) {
    document.body.classList.add('embedded-regulatory-editor');
    document.getElementById('cancel').addEventListener('click', event => {
        event.preventDefault();
        window.parent.postMessage({type: 'regulatory-rule-close'}, location.origin);
    });
    document.addEventListener('keydown', event => {
        if (event.key === 'Escape') window.parent.postMessage({type: 'regulatory-rule-close'}, location.origin);
    });
}
// 监管路由规则新增 / 编辑：/c2-regulatory-edit.html 为新增，/c2-regulatory-edit.html?rule=规则编码 为编辑。
// 适用范围、能力标签和备注在同一个表单里，一次提交、一个版本。监管规则不再有附加触发条件（相关判断在 C1 配置）。
// 列表在 /c2-regulatory.html；共用的接口与字典在 c2-regulatory-common.js（须先引入）。
const state = {
    ruleId: new URLSearchParams(location.search).get('rule'), view: null, rules: []
};

// ---- 表单 ----
/** 新增时的默认编码：列表里还没有的最小 REG-00N */
function nextRuleId() {
    const used = new Set(state.rules.map(r => r.ruleId));
    let next = 1;
    while (used.has(`REG-${String(next).padStart(3, '0')}`)) next++;
    return `REG-${String(next).padStart(3, '0')}`;
}

/** 旧版规则（旧页面保存的自由条件树）里的币种、国家：按原条件树尽量回填。 */
function legacyPicks(tree) {
    const picks = {currency: null, bankCountry: null};
    (function walk(node) {
        if (!node || typeof node !== 'object') return;
        if (Array.isArray(node.children)) return node.children.forEach(walk);
        const value = node.operator === 'IN' ? (Array.isArray(node.value) ? node.value[0] : node.value) : node.value;
        if (node.operator !== 'NE' && typeof value === 'string') {
            if (node.field === 'paymentCurrency' && !picks.currency) picks.currency = value;
            if (node.field === 'beneficiaryBankCountry' && !picks.bankCountry) picks.bankCountry = value;
        }
    })(tree);
    return picks;
}

/** 适用范围的下拉项：币种取字段库「交易币种」可选值，受益行国家取 ALL + ISO 3166-1；指定的取值已不可用时回到默认项。 */
function renderScopeOptions(currency, country) {
    c2$('currency').innerHTML = c2Dict.currencies.length
        ? c2Dict.currencies.map(v => `<option value="${c2Esc(v)}">${c2Esc(v)}</option>`).join('')
        : '<option value="">字段库缺少「交易币种」可选值</option>';
    c2$('bankCountry').innerHTML = c2Dict.countries.map(x =>
        `<option value="${c2Esc(x.code)}">${c2Esc(x.name ? `${x.code} · ${x.name}` : x.code)}</option>`).join('');
    c2$('currency').value = c2Dict.currencies.includes(currency) ? currency : (c2Dict.currencies[0] || '');
    c2$('bankCountry').value = c2Dict.countries.some(x => x.code === country) ? country : 'ALL';
}

function renderTags(selected) {
    c2$('tags').innerHTML = c2Dict.tags.map(t => `<label class="tagcheck"><input name="tag" type="checkbox" value="${c2Esc(t.tagCode)}" ${selected.includes(t.tagCode) ? 'checked' : ''}><span>${c2Esc(t.tagCode)}</span><span class="muted">${c2Esc(t.tagName)}</span></label>`).join('')
        || '<div class="muted">能力标签字典为空，请先在合作方新增 / 编辑页维护能力标签。</div>';
}

const checkedTags = () => [...document.querySelectorAll('[name="tag"]:checked')].map(c => c.value);

// 把接口返回的规则填入表单；传空时是空白的新增表单
function fill(view = null) {
    state.view = view;
    const picks = view?.legacy ? legacyPicks(view.condition) : view || {};
    c2$('ruleId').value = view ? view.ruleId : nextRuleId();
    c2$('ruleId').readOnly = true;   // 新增时系统生成默认编码，编辑时不可修改：两种情况都不允许手工输入
    c2$('ruleIdLabel').textContent = view ? '规则编码（不可修改）' : '规则编码（系统自动生成）';
    c2$('ruleName').value = view?.ruleName || '';
    c2$('enabled').value = String(view ? view.enabled : true);
    c2$('effectiveFrom').value = c2Minute(view?.effectiveFrom) || c2NowHkt();
    c2$('effectiveTo').value = c2Minute(view?.effectiveTo);
    c2$('remark').value = view?.remark || '';
    renderScopeOptions(String(picks.currency || '').toUpperCase(), String(picks.bankCountry || '').toUpperCase());
    renderTags(view ? view.requirement.requiredTags : []);
    c2$('legacyHint').style.display = view?.legacy ? 'block' : 'none';
    c2$('legacyHint').textContent = `该规则由旧版条件树创建，当前仍按原条件执行：${view?.conditionText || ''}。表单已按原条件里的币种、国家尽量回填，请核对上方适用范围后保存；保存后改为按「交易币种 + 受益行国家」执行。`;
    c2$('formTitle').textContent = view ? '编辑监管规则' : '新增监管规则';
    document.title = view ? `HSG RELAY | 编辑监管规则 · ${view.ruleId}` : 'HSG RELAY | 新增监管规则';
    c2$('simulate').style.display = view ? '' : 'none';
    c2$('formError').textContent = '';
    c2$('formGood').textContent = '';
    preview();
}

/** 新增 / 编辑页的保存请求。 */
function request() {
    return {
        ruleId: c2$('ruleId').value.trim(),
        ruleName: c2$('ruleName').value.trim(),
        ruleCode: 'C2',
        scope: 'GLOBAL',
        currency: c2$('currency').value,
        bankCountry: c2$('bankCountry').value,
        requirement: {type: 'PROVIDER_CAPABILITY', requiredTags: checkedTags()},
        onFailure: {reasonCode: 'REG_RULE_NOT_MET'},
        enabled: c2$('enabled').value === 'true',
        versionNo: state.view?.versionNo ?? null,
        effectiveFrom: c2$('effectiveFrom').value || null,
        effectiveTo: c2$('effectiveTo').value || null,
        remark: c2$('remark').value.trim() || null
    };
}

// ---- 规则预览（右侧）：用几句话复述当前配置 ----
function preview() {
    const tags = checkedTags();
    const period = c2$('effectiveFrom').value
        ? `${c2ShowTime(c2$('effectiveFrom').value)} 起 · ${c2$('effectiveTo').value ? c2ShowTime(c2$('effectiveTo').value) + ' 止' : '长期有效'}`
        : '—';
    c2$('preview').innerHTML = `<div>适用范围：交易币种 <b>${c2Esc(c2$('currency').value || '—')}</b> 且受益行国家 <b>${c2Esc(c2$('bankCountry').value ? c2CountryLabel(c2$('bankCountry').value) : '—')}</b>；交易落在适用范围内即触发</div>
  <div>${tags.length ? `命中后：候选合作方须具备 ${tags.map(tag => `<b title="${c2Esc(c2TagName(tag))}">${c2Esc(tag)}</b>`).join('、')}（共 ${tags.length} 项，须全部具备）；缺少任一项即剔除该候选路由，返回 <b>REG_RULE_NOT_MET</b>。`
        : '<span class="c2-warn">尚未选择能力标签，保存前至少勾选一项。</span>'}</div>
  <div>有效期（HKT）：${c2Esc(period)}；状态：<b>${c2$('enabled').value === 'true' ? '启用' : '停用'}</b></div>`;
}

async function copyJson() {
    try {
        await navigator.clipboard.writeText(JSON.stringify(request(), null, 2));
        c2$('formGood').textContent = '已复制到剪贴板';
    } catch (e) {
        c2$('formError').textContent = '浏览器禁止复制，请使用开发者工具查看';
    }
}

// ---- 页面 ----
async function show() {
    const editing = !!state.ruleId;
    c2$('formTitle').textContent = editing ? '编辑监管规则' : '新增监管规则';
    c2$('version').textContent = editing ? `规则编码 ${state.ruleId} · 不可修改` : '规则编码由系统自动生成';
    document.title = editing ? `HSG RELAY | 编辑监管规则 · ${state.ruleId}` : 'HSG RELAY | 新增监管规则';
    c2$('pageError').textContent = '';
    c2$('loading').hidden = false;
    try {
        // 编辑：按编码载入这一条；新增：载入列表，用于给出默认编码并提示编码重复
        const [, rules] = await Promise.all([
            c2LoadDict(),
            state.ruleId ? c2Api(`/regulatory-rules/${encodeURIComponent(state.ruleId)}`) : c2Api('/regulatory-rules')
        ]);
        c2$('loading').hidden = true;
        c2$('editor').classList.remove('hidden');
        if (state.ruleId) fill(rules);
        else {
            state.rules = rules;
            fill(null);
        }
    } catch (e) {
        // 多为规则已在别处被删除：页头的「返回监管路由规则」可回到列表重新选择
        c2$('loading').hidden = true;
        c2$('editor').classList.add('hidden');
        c2$('pageError').textContent = `${e.message}。请返回监管路由规则列表重新选择。`;
    }
}

for (const id of ['currency', 'bankCountry', 'enabled', 'effectiveFrom', 'effectiveTo']) c2$(id).addEventListener('change', preview);
c2$('tags').addEventListener('change', preview);
c2$('copy').onclick = copyJson;

c2$('ruleForm').onsubmit = async e => {
    e.preventDefault();
    c2$('save').disabled = true;
    c2$('formError').textContent = '';
    c2$('formGood').textContent = '';
    try {
        const inData = request();
        if (!state.view && state.rules.some(r => r.ruleId === inData.ruleId)) throw new Error('规则编码已存在，请编辑现有规则或更换编码');
        if (!inData.requirement.requiredTags.length) throw new Error('请至少选择一个能力标签');
        if (inData.effectiveTo && inData.effectiveTo <= inData.effectiveFrom) throw new Error('失效时间必须晚于生效时间');
        const creating = !state.view;
        const saved = await c2Api('/regulatory-rules', {method: 'POST', body: JSON.stringify(inData)});
        c2MarkChanged();
        // 新增成功后地址栏换成编辑地址：刷新、后退再进来都是编辑这条规则
        if (creating && !embeddedRegulatoryEditor) history.replaceState(null, '', `/c2-regulatory-edit.html?rule=${encodeURIComponent(saved.ruleId)}`);
        state.ruleId = saved.ruleId;
        fill(saved);
        c2$('formGood').textContent = `已保存监管规则 ${saved.ruleId}，版本 ${saved.versionNo}。${saved.enabled ? '' : '规则已停用，C2 判定不执行。'}可在「C2 合规限制」页模拟验证。`;
        if (embeddedRegulatoryEditor) window.parent.postMessage({type: 'regulatory-rule-saved', ruleId: saved.ruleId}, location.origin);
    } catch (e) {
        c2$('formError').textContent = e.message;
    } finally {
        c2$('save').disabled = false;
    }
};

show();
