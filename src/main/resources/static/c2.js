'use strict';
const c2$ = id => document.getElementById(id);
const c2Esc = value => String(value ?? '').replace(/[&<>"']/g, c => ({
    '&': '&amp;',
    '<': '&lt;',
    '>': '&gt;',
    '"': '&quot;',
    "'": '&#39;'
}[c]));
const c2Key = str => String(str || '');
const c2Api = async (path, opt = {}) => {
    const res = await fetch('/api/c2' + path, {
        ...opt,
        headers: {'Content-Type': 'application/json', ...(opt.headers || {})}
    });
    const data = await res.json().catch(() => ({error: '服务器未返回 JSON'}));
    if (!res.ok) throw new Error(data.error || data.message || '请求失败：' + res.status);
    return data;
};
const c2State = {providers: [], fields: []};
// C2 校验过程按配置生成，页面不再固定写死限制规则组：
//   「监管路由要求」= 每条生效的监管路由规则一个叶子（/api/c2/regulatory-rules）；「全局附加条件」= 配置了才有（/api/c2/condition）。
// 说明面板的「校验顺序与配置来源」与模拟结果的「校验过程」共用下面这份组定义，叶子来自配置或接口返回的 groups[].leaves。
const c2Logic = {AND: '全部满足 AND', SINGLE: '单项判断'};
const c2Groups = [
    {code: 'REGULATORY', title: '监管路由要求已满足', logic: 'SINGLE', reason: 'REG_RULE_NOT_MET', leaves: []}
];
const c2GlobalGroup = {code:'GLOBAL_CONDITION', title:'全局附加条件已满足', logic:'SINGLE', reason:'C2_CONDITION_NOT_MET', leaves:[['globalCondition','全局附加条件不满足']]};
const c2Group = code => c2Groups.find(g => g.code === code) || (code === 'GLOBAL_CONDITION' ? c2GlobalGroup : {title: code, logic: 'SINGLE', leaves: []});
// 当前配置：生效中的监管规则（叶子标签用规则编号和名称）与是否配置了全局附加条件
const c2Config = {rules: [], globalConfigured: false};
const c2RuleLabel = id => { const r = c2Config.rules.find(x => x.ruleId === id); return `监管规则 ${id}${r && r.ruleName ? ' · ' + r.ruleName : ''} 能力要求不满足`; };

/**
 * 规则组内的叶子条件。AND 连接同组的两个叶子：说明面板的卡片较窄，AND 放在上一行末尾以免折行（joinAfter）；校验过程放在下一个叶子之前。
 * tail 生成每个叶子「等于 false」之后的内容（说明面板不带）。
 */
function c2LeafRows(group, tail, joinAfter = false) {
    const join = n => n > 0 && n < group.leaves.length ? '<span class="c2-join">AND</span>' : '';
    return group.leaves.map(([field, label], n) => `<div class="c2-leaf">${joinAfter ? '' : join(n)}<span>${c2Esc(label)}</span><span class="muted">等于</span><code>false</code>${tail ? tail(field) : ''}${joinAfter ? join(n + 1) : ''}</div>`).join('');
}

/** 「C2 校验顺序与配置来源」：按配置列出规则组（每条生效监管规则一个叶子）和全局附加条件，不满足时返回的原因码和配置来源。 */
// 规则组默认收起（只显示根条件组和最终判定），点「展开规则组」再看各组明细
function c2ConfiguredGroups() {
    const groups = [{...c2Groups[0], leaves: c2Config.rules.filter(r => r.enabled).map(r => ['rule:' + r.ruleId, c2RuleLabel(r.ruleId)])}];
    if (c2Config.globalConfigured) groups.push(c2GlobalGroup);
    return groups;
}

function c2RenderStructure() {
    const groups = c2ConfiguredGroups();
    c2$('c2Structure').innerHTML = `<div class="c2-root">根条件组（${groups.length} 项）<span class="badge pending">全部满足 AND</span></div>
 <div class="c2-groups collapsed" id="c2StructureGroups">${groups.map((g, i) => `<div class="c2-group">
 <div class="c2-group-head"><span class="c2-order">${i + 1}</span><b>${c2Esc(g.title)}</b></div>
 <div class="c2-logic">${c2Esc(c2Logic[g.logic])}</div>
 ${g.leaves.length ? c2LeafRows(g, null, true) : '<div class="c2-leaf"><span class="muted">尚未配置监管路由规则，本项没有判断条件</span></div>'}
 <div class="c2-group-foot"><span class="muted">不满足 →</span><code>${c2Esc(g.reason)}</code></div>
 <div class="c2-source">${g.code === 'GLOBAL_CONDITION' ? '<a href="#c2ConditionPanel">字段库条件 ↑</a>在本页维护'
     : '<a href="/c2-regulatory.html">监管路由规则 ↗</a>能力标签在合作方编辑页维护'}</div>
</div>`).join('')}</div>
 <div class="c2-final"><b>最终判定</b>　全部规则组满足 → C2 PASS；任一规则组不满足 → C2 FAIL，记录全部命中原因。</div>`;
}

/** 读取配置：生效中的监管路由规则、是否配置了全局附加条件。 */
async function c2LoadConfig() {
    const [rules, condition] = await Promise.all([c2Api('/regulatory-rules'), c2Api('/condition')]);
    c2Config.rules = rules;
    c2Config.globalConfigured = !!(condition && condition.conditionJson);
    c2RenderStructure();
}

function c2ToggleStructure() {
    const collapsed = c2$('c2StructureGroups').classList.toggle('collapsed');
    c2$('c2StructureToggle').textContent = collapsed ? '展开规则组' : '收起规则组';
}

// 模拟面板有专门输入项的九个交易要素；字段库里其余已启用的 C2 字段由 c2RenderVariableInputs 自动生成取值控件
const c2FixedFields = ['paymentCurrency', 'debitCurrency', 'beneficiaryBankCountry', 'beneficiaryAddressCountry', 'beneficiaryRegion', 'orderingCountry', 'clientCountry', 'intermediaryCountry', 'purpose'];

function c2Field(code) {
    return c2State.fields.find(f => f.fieldCode === code) || c2State.fields[0];
}

async function c2SyncSimCapabilities() {
    try {
        const tags = await c2Api('/providers/' + encodeURIComponent(c2$('c2SimProvider').value) + '/capabilities');
        c2$('c2SimTags').textContent = tags.join(', ') || '无';
    } catch (e) {
        c2$('c2SimTags').textContent = e.message;
    }
}

async function c2Simulate() {
    const keys = {
        paymentCurrency: 'c2SimPaymentCurrency',
        debitCurrency: 'c2SimDebitCurrency',
        beneficiaryBankCountry: 'c2SimBeneficiaryBankCountry',
        beneficiaryAddressCountry: 'c2SimBeneficiaryAddressCountry',
        beneficiaryRegion: 'c2SimBeneficiaryRegion',
        orderingCountry: 'c2SimOrderingCountry',
        clientCountry: 'c2SimClientCountry',
        intermediaryCountry: 'c2SimIntermediaryCountry',
        purpose: 'c2SimPurpose'
    };
    // 董事、UBO 国籍分别提交，供监管规则的附加触发条件使用；合并字段照旧提交
    const directors = c2$('c2SimDirectorNationalities').value.split(',').map(x => x.trim()).filter(Boolean);
    const ubos = c2$('c2SimUboNationalities').value.split(',').map(x => x.trim()).filter(Boolean);
    const req = {
        providerCode: c2$('c2SimProvider').value,
        directorUboNationalities: [...directors, ...ubos],
        directorNationalities: directors,
        uboNationalities: ubos,
        variables: {}
    };
    for (const [key, id] of Object.entries(keys)) req[key] = c2$(id).value || null;
    // 附加触发条件字段的取值：选「（不提供）」或留空的不提交，该字段按「本次没有取值」处理
    for (const field of c2State.fields.filter(f => !c2FixedFields.includes(f.fieldCode))) {
        const value = c2$('c2Var_' + field.fieldCode)?.value.trim();
        if (value) req.variables[field.fieldCode] = value;
    }
    c2$('c2SimResult').innerHTML = '<div class="notice">模拟计算中...</div>';
    try {
        const res = await c2Api('/simulate', {method: 'POST', body: JSON.stringify(req)});
        let html = `<div class="result ${res.passed ? '' : 'error'}">${res.reasonCode === 'SKIPPED' ? '↷ C2 已跳过' : res.passed ? '✓ C2 校验通过' : '✕ C2 校验失败'}</div>
 <p class="caps">返回原因码：<b>${c2Esc(res.reasonCode)}</b></p><p class="muted">${c2Esc(res.note)}</p>${c2RenderChecks(res)}`;
        if (res.hits.length) {
            html += '<h2>命中限制（按 C2 序号排序）</h2>';
            html += res.hits.map(h => `<div class="trace"><span class="badge fail">${c2Esc(h.reasonCode)}</span>
 <div style="margin-top:5px"><b>${c2Esc(h.ruleId)}</b> · ${c2Esc(h.field)}</div><div class="muted">${c2Esc(h.detail)}</div></div>`).join('');
        }
        if (res.regulatoryChecks.length) {
            html += '<h2 style="margin:15px 0 8px">监管规则执行过程</h2>';
            html += res.regulatoryChecks.map(r => {
                // 附加条件编译出了表达式却未触发、也没有缺值 / 失效说明：说明范围已命中，是附加条件本身未命中
                const miss = r.triggerExpression && !r.triggered && !r.note
                    ? '交易落在规则范围内，但附加触发条件未命中'
                    : `条件未命中（本次交易币种 / 受益行国家：${c2Esc(req.paymentCurrency)} / ${c2Esc(req.beneficiaryBankCountry)}）`;
                return `<div class="trace"><b>${c2Esc(r.ruleId)}</b>
 <span class="badge ${r.triggered ? 'pending' : 'pass'}">${r.triggered ? '触发' : '未触发'}</span>
 <div class="muted">${r.triggered ? '缺失标签：' + (r.missingTags.join(', ') || '无') : miss}</div>
 <div class="code" style="margin-top:6px">${c2Esc(r.condition)}</div>${r.triggerCondition ? `<div class="code" style="margin-top:4px">附加触发条件：${c2Esc(r.triggerCondition)}${r.triggerExpression ? `\n表达式：${c2Esc(r.triggerExpression)}` : ''}</div>` : ''}${r.note ? `<div class="c2-note">${c2Esc(r.note)}</div>` : ''}${r.expression ? `<div class="muted" style="margin-top:4px">旧版条件树，按原表达式执行：${c2Esc(r.expression)}</div>` : ''}</div>`;
            }).join('');
        }
        c2$('c2SimResult').innerHTML = html;
    } catch (e) {
        c2$('c2SimResult').innerHTML = `<div class="result error">${c2Esc(e.message)}</div>`;
    }
}

function c2LeafNote(leaf, res) {
    if (leaf.field === 'globalCondition') return leaf.hit ? '附加条件未满足或配置失效' : '附加条件已满足';
    if (leaf.field.startsWith('rule:')) {
        const id = leaf.field.slice(5), check = (res.regulatoryChecks || []).find(c => c.ruleId === id);
        if (leaf.hit) return `触发且缺少能力标签：${c2Esc((leaf.ruleIds || []).join(', '))}（合作方能力标签：${c2Esc(res.providerCapabilities.join(', ') || '无')}）`;
        return check && !check.triggered ? '本笔交易未触发该规则' : '已触发，合作方能力标签齐全';
    }
    return '';
}

/** 校验过程里一个叶子条件的标签：监管规则叶子按配置取规则编号和名称。 */
const c2LeafLabel = field => field.startsWith('rule:') ? c2RuleLabel(field.slice(5))
    : field === 'globalCondition' ? '全局附加条件不满足' : field;

/** 「校验过程」：接口按规则组返回判断结果（groups），逐组给出 PASS / FAIL，以及每个叶子本次的实际取值（期望均为 false）。 */
function c2RenderChecks(res) {
    const groups = res.groups || [];
    if (!groups.length) return '';
    const failed = groups.filter(g => !g.passed);
    const rows = groups.map(g => {
        const meta = {...c2Group(g.code), leaves: (g.leaves || []).map(l => [l.field, c2LeafLabel(l.field)])};
        const actual = field => {
            const leaf = g.leaves.find(x => x.field === field) || {};
            return `<span class="c2-join">→</span><code class="actual ${leaf.hit ? 'hit' : ''}">实际 ${leaf.hit ? 'true' : 'false'}</code><span class="muted">${c2LeafNote(leaf, res)}</span>`;
        };
        return `<div class="c2-check ${g.passed ? '' : 'fail'}">
 <div class="c2-check-head"><span class="badge ${g.passed ? 'pass' : 'fail'}">${g.passed ? 'PASS' : 'FAIL'}</span><b>${g.order}. ${c2Esc(meta.title)}</b>${g.passed ? '' : `<span class="muted">不满足 →</span><code>${c2Esc(g.reasonCode)}</code>`}<span class="c2-logic">${c2Esc(c2Logic[meta.logic])}</span></div>
 ${c2LeafRows(meta, actual)}
</div>`;
    }).join('');
    const reasons = [...new Set(res.hits.map(h => h.reasonCode))].join('、');
    return `<h2 style="margin:15px 0 4px">校验过程</h2><div class="muted" style="margin-bottom:8px">根条件组（${groups.length} 项）· 全部满足 AND</div>${rows}
 <div class="c2-final" style="margin:10px 0 0"><b>最终判定</b>　${res.passed ? '全部规则组满足 → C2 PASS'
        : `第 ${failed.map(g => g.order).join('、')} 项不满足 → C2 FAIL，记录全部命中原因：${c2Esc(reasons)}`}</div>`;
}

function c2FillSelect(id, fieldCode, defaultValue, optional = false) {
    const field = c2Field(fieldCode);
    const options = (optional ? '<option value="">— 不填写 —</option>' : '') + field.options.map(v => `<option value="${c2Esc(v)}" ${v === defaultValue ? 'selected' : ''}>${c2Esc(v)}</option>`).join('');
    c2$(id).innerHTML = options;
    c2$(id).value = defaultValue || '';
}

/** 监管规则可按任意 ISO 国家配置；受益行国家在字段库可选值之外补齐其余 ISO 代码，这类规则才能在这里模拟。 */
function c2AddIsoCountries(id, countries) {
    const select = c2$(id), known = new Set(Array.from(select.options, option => option.value.toUpperCase()));
    select.insertAdjacentHTML('beforeend', countries.filter(x => x.code !== 'ALL' && !known.has(x.code))
        .map(x => `<option value="${c2Esc(x.code)}">${c2Esc(x.name ? `${x.code} · ${x.name}` : x.code)}</option>`).join(''));
}

/** 模拟面板为字段库里其余已启用的 C2 字段（九个固定交易要素之外）自动生成取值控件；保留仍有效的已填取值。 */
function c2RenderVariableInputs() {
    const extra = c2State.fields.filter(f => !c2FixedFields.includes(f.fieldCode));
    const kept = Object.fromEntries(extra.map(f => [f.fieldCode, c2$('c2Var_' + f.fieldCode)?.value.trim() || '']));
    c2$('c2SimVariables').innerHTML = extra.length ? '<div class="c2-subhead">附加触发条件字段（按字段库生成）</div><div class="layout2">' + extra.map(f => {
        const id = 'c2Var_' + f.fieldCode, label = `${c2Esc(f.fieldName)} <span class="muted">${c2Esc(f.fieldCode)}</span>`;
        const blank = '<option value="">（不提供）</option>';
        const control = f.dataType === 'BOOLEAN'
            ? `<select id="${id}" aria-label="${c2Esc(f.fieldName)}">${blank}<option value="true">true</option><option value="false">false</option></select>`
            : ['DECIMAL', 'INTEGER'].includes(f.dataType)
                ? `<input id="${id}" type="number" step="any" placeholder="（不提供）" aria-label="${c2Esc(f.fieldName)}">`
                : f.options.length
                    ? `<select id="${id}" aria-label="${c2Esc(f.fieldName)}">${blank}${f.options.map(v => `<option value="${c2Esc(v)}">${c2Esc(v)}</option>`).join('')}</select>`
                    : `<input id="${id}" placeholder="（不提供）" aria-label="${c2Esc(f.fieldName)}">`;
        return `<div class="field"><label>${label}</label>${control}</div>`;
    }).join('') + '</div>' : '';
    // 重绘后恢复之前填的取值；该值已不是可选项时不恢复
    for (const f of extra) {
        const input = c2$('c2Var_' + f.fieldCode), value = kept[f.fieldCode];
        if (value && (input.tagName !== 'SELECT' || Array.from(input.options, o => o.value).includes(value))) input.value = value;
    }
}

async function c2Init() {
    try {
        const [providers, fields, options] = await Promise.all([fetch('/api/providers').then(r => r.json()), c2Api('/fields'), c2Api('/regulatory-rules/options').catch(() => null)]);
        c2State.providers = providers;
        c2State.fields = fields;
        if (!fields.length) throw new Error('C2 字段库为空');
        c2$('c2SimProvider').innerHTML = providers.map(p => `<option value="${c2Esc(p.code)}">${c2Esc(p.code)} · ${c2Esc(p.name)}</option>`).join('');
        c2$('c2SimProvider').value = 'PROV-HO';
        c2FillSelect('c2SimPaymentCurrency', 'paymentCurrency', 'CNY');
        c2FillSelect('c2SimDebitCurrency', 'debitCurrency', 'CNY', true);
        c2FillSelect('c2SimBeneficiaryBankCountry', 'beneficiaryBankCountry', 'CN');
        c2AddIsoCountries('c2SimBeneficiaryBankCountry', options?.countries || []);
        c2FillSelect('c2SimBeneficiaryAddressCountry', 'beneficiaryAddressCountry', 'CN', true);
        c2FillSelect('c2SimBeneficiaryRegion', 'beneficiaryRegion', '', true);
        c2FillSelect('c2SimOrderingCountry', 'orderingCountry', 'HK', true);
        c2FillSelect('c2SimClientCountry', 'clientCountry', '', true);
        c2FillSelect('c2SimIntermediaryCountry', 'intermediaryCountry', '', true);
        c2FillSelect('c2SimPurpose', 'purpose', '', true);
        c2RenderVariableInputs();
        await c2SyncSimCapabilities();
    } catch (e) {
        c2$('c2SimResult').innerHTML = `<div class="result error">页面初始化失败：${c2Esc(e.message)}</div>`;
    }
}

c2RenderStructure();
c2$('c2StructureToggle').onclick = c2ToggleStructure;
c2Init();
c2LoadConfig().catch(e => { c2$('c2Structure').innerHTML = '<div class="err">读取 C2 配置失败：' + c2Esc(e.message) + '</div>'; });
