'use strict';
const el = id => document.getElementById(id), esc = x => String(x ?? '—').replace(/[&<>"']/g, c => ({
    '&': '&amp;',
    '<': '&lt;',
    '>': '&gt;',
    '"': '&quot;',
    "'": '&#39;'
}[c]));
let revision;
const fieldDefs = [
    ['includeProviders', '合作方', new URLSearchParams(location.search).get('includeProvider') || ''],
    ['paymentId', '交易编号', 'DEMO-001'],
    ['clientId', '客户', 'C10002', 'client'],
    // 国籍是多值（董事、UBO 各自的国籍清单）：多选下拉，选项与 C2 页受益行国家同一份 ISO 清单
    ['directorUboNationalities', '董事/UBO国籍', 'CN', 'country-multi'],
    ['debitCurrency', '扣账币种', 'USD', 'currency'],
    ['paymentCurrency', '交易币种', 'USD', 'currency'],
    ['amount', '交易金额', '10000', 'number'],
    ['chargeOption', '扣费方式', 'SHA', ['OUR', 'SHA', 'BEN']],
    ['beneficiaryBankCountry', '受益银行国家', 'US'],
    ['beneficiaryAddressCountry', '受益人国家', 'US'],
    ['beneficiaryBankBic', '受益行 BIC', 'CHASUS33'],
    ['beneficiaryRegion', '受益地区', ''],
    ['clientCountry', '客户国家', 'HK'],
    ['paymentType', '交易类型', 'TRADE', ['TRADE', 'TREASURY', 'INTRAGROUP', 'PAYROLL', 'FEE', 'REFUND', 'OTHER']],
    ['flowCategory', '流转类别', 'STANDARD', ['STANDARD', 'PSP', 'WEB3']],
    ['requestedValueDate', '请求起息日', '', 'date'],
    ['at', '香港模拟时间', '', 'datetime-local'],
    ['intermediaryCountry', '中间银行国家', ''],
    ['purpose', '交易用途', '']
];

async function api(path, options) {
    const res = await fetch('/api' + path, {...options, headers: {'Content-Type': 'application/json'}});
    const body = await res.json();
    if (!res.ok) throw Error(body.error || body.message || `HTTP ${res.status}`);
    return body;
}

// 页面不展示 C10（外汇窗口）检查项：后端仍执行，只是不在过滤结果和判断依据里列出；「完整响应 JSON」保留原样。
const shownChecks = c => (c.checks || []).filter(x => x.code !== 'C10');

function renderResult(r) {
    const top = r.route;
    el('result').innerHTML = `<h2>Check 结果 <span class="${top ? 'ok' : 'bad'}">${esc(r.result)}</span></h2><div class="summary">${top ? `主路由 <b>${esc(top.providerCode)} / ${esc(top.fxVenue)}</b> · 总分 ${esc(top.totalScore)} · 成本 HKD ${esc(top.estimatedCostHkd)} · 起息日 ${esc(top.valueDate)}` : `转人工处理：<b>${esc(r.reasonCode)}</b>${r.nextFxWindow ? ` · 下一窗口 ${esc(r.nextFxWindow)}` : ''}`}</div><p>备选：${r.alternatives.map(c => `${esc(c.providerCode)} / ${esc(c.fxVenue)}`).join('；') || '—'}</p><p class="muted">决策 ${esc(r.decisionId)} · 配置版本 ${r.configRevision} · 必须运营审核</p><div class="scroll"><table><thead><tr><th>排名 / 候选</th><th>过滤结果</th><th>起息日</th><th>成本 HKD</th><th>C5 / C7 / C8 / C9</th><th>总分</th></tr></thead><tbody>${r.candidates.slice().sort((a, b) => (a.rank ?? 999) - (b.rank ?? 999)).map(c => `<tr><td>${c.rank ?? '剔除'} · ${esc(c.providerCode)}<br>${esc(c.fxVenue)}</td><td>${shownChecks(c).map(x => `<div class="${x.passed ? 'ok' : 'bad'}">${esc(x.code)} ${x.detail?.reasonCode === 'SKIPPED' || String(x.detail).startsWith('SKIPPED') ? '已跳过' : x.passed ? '通过' : esc(x.reasons.join(', '))}</div>`).join('')}</td><td>${esc(c.valueDate)}</td><td>${esc(c.estimatedCostHkd)}</td><td>${['C5', 'C7', 'C8', 'C9'].map(k => esc(c.scores[k])).join(' / ')}</td><td>${esc(c.totalScore)}</td></tr>`).join('')}</tbody></table></div>${r.candidates.map(c => `<details><summary>${esc(c.providerCode)} / ${esc(c.fxVenue)} · 判断依据</summary><pre>${esc(JSON.stringify({
        filters: shownChecks(c),
        C5: c.c5
    }, null, 2))}</pre></details>`).join('')}<p class="muted">${r.messages.map(esc).join('<br>')}</p><details><summary>完整响应 JSON</summary><pre>${esc(JSON.stringify(r, null, 2))}</pre></details>`;
}

async function loadConfig() {
    const v = await api('/routing/config');
    revision = v.revision;
    el('config').value = JSON.stringify(v.config, null, 2);
    el('configMessage').textContent = `当前版本 ${revision}`;
    return v;
}

async function init() {
    try {
        const [clients, v, c2Options] = await Promise.all([api('/clients'), loadConfig(), api('/c2/regulatory-rules/options')]);
        const currencies = Object.keys(v.config.hkdRates);
        const countries = (c2Options.countries || []).filter(x => x.code !== 'ALL');
        el('fields').innerHTML = fieldDefs.map(([id, label, value, type]) => {
            if (type === 'country-multi') return multiSelectHtml(id, label, countries, value);
            let options = Array.isArray(type) ? type : type === 'currency' ? currencies : type === 'client' ? clients.map(c => c.clientId) : null;
            return `<label>${esc(label)}${options ? `<select id="${id}">${options.map(o => `<option ${o === value ? 'selected' : ''}>${esc(o)}</option>`).join('')}</select>` : `<input id="${id}" value="${esc(value)}" type="${type || 'text'}" ${type === 'number' ? 'min="0.000001" step="any"' : ''}>`}</label>`;
        }).join('');
        initMultiSelect('directorUboNationalities');
    } catch (e) {
        el('error').textContent = e.message;
    }
}

/** 多选下拉：收起时同普通输入框、显示已选值，展开后是带复选框的选项列表，可按代码或名称筛选；取值见 multiValues。 */
function multiSelectHtml(id, label, items, value) {
    const selected = String(value || '').split(',').map(x => x.trim()).filter(Boolean);
    return `<div class="multi-field"><span id="${id}-label">${esc(label)}</span><details class="multi" id="${id}"><summary aria-labelledby="${id}-label ${id}-value"><span class="multi-value" id="${id}-value"></span><span class="multi-arrow" aria-hidden="true">⌄</span></summary><div class="multi-menu"><input class="multi-search" type="search" placeholder="输入代码或名称筛选" aria-label="筛选${esc(label)}" autocomplete="off"><div class="multi-options">${items.map(x => `<label${selected.includes(x.code) ? ' class="selected"' : ''}><input type="checkbox" value="${esc(x.code)}" ${selected.includes(x.code) ? 'checked' : ''}><span>${esc(x.name ? `${x.code} · ${x.name}` : x.code)}</span></label>`).join('')}</div><p class="multi-empty" hidden>没有匹配的国家</p><div class="multi-foot"><span class="multi-count"></span><button type="button" class="btn secondary tiny">完成</button></div></div></details></div>`;
}

function initMultiSelect(id) {
    const details = el(id), summary = details.querySelector('summary'), search = details.querySelector('.multi-search');
    const labels = Array.from(details.querySelectorAll('.multi-options label'));
    const boxes = Array.from(details.querySelectorAll('input[type=checkbox]'));
    // 收起时的显示与「已选 N 项」：按选项顺序列出已勾选的值
    const sync = () => {
        const checked = boxes.filter(b => b.checked).map(b => b.value);
        el(`${id}-value`).textContent = checked.join(', ') || '未选择';
        details.querySelector('.multi-count').textContent = `已选 ${checked.length} 项`;
    };
    const filter = () => {
        const q = search.value.trim().toUpperCase();
        let shown = 0;
        for (const l of labels) {
            l.hidden = !l.textContent.toUpperCase().includes(q);
            if (!l.hidden) shown++;
        }
        details.querySelector('.multi-empty').hidden = shown > 0;
    };
    details.addEventListener('change', e => {
        if (e.target.type !== 'checkbox') return;
        e.target.closest('label').classList.toggle('selected', e.target.checked);
        sync();
    });
    details.addEventListener('toggle', () => {
        // 每次展开都从完整清单开始，焦点直接落在筛选框上，并滚到第一个已选项
        if (!details.open) return;
        search.value = '';
        filter();
        search.focus();
        const list = details.querySelector('.multi-options'), first = boxes.find(b => b.checked && !b.parentNode.hidden);
        if (first) list.scrollTop += first.parentNode.getBoundingClientRect().top - list.getBoundingClientRect().top;
    });
    details.addEventListener('keydown', e => {
        if (e.key === 'Escape' && details.open) {
            details.removeAttribute('open');
            summary.focus();
        }
    });
    // 筛选框里回车只筛选，不触发表单提交（执行 Check）
    search.addEventListener('input', filter);
    search.addEventListener('keydown', e => {
        if (e.key === 'Enter') e.preventDefault();
    });
    details.querySelector('.multi-foot button').onclick = () => {
        details.removeAttribute('open');
        summary.focus();
    };
    sync();
}

// 点击下拉以外的位置收起
document.addEventListener('click', e => document.querySelectorAll('details.multi[open]').forEach(d => {
    if (!d.contains(e.target)) d.removeAttribute('open');
}));

/** 多选下拉的取值：按选项顺序取已勾选的值（一项都没勾为空清单）。 */
const multiValues = id => Array.from(el(id).querySelectorAll('input[type=checkbox]:checked'), b => b.value);

el('routeForm').addEventListener('submit', async e => {
    e.preventDefault();
    el('error').textContent = '';
    el('run').disabled = true;
    try {
        let req = {};
        for (const [id] of fieldDefs) req[id] = el(id).value || null;
        req.amount = Number(req.amount);
        req.includeProviders = (req.includeProviders || '').split(',').map(x => x.trim()).filter(Boolean);
        req.directorUboNationalities = multiValues('directorUboNationalities');
        if (req.at) req.at += '+08:00';
        renderResult(await api('/routing/simulate', {method: 'POST', body: JSON.stringify(req)}));
    } catch (e) {
        el('error').textContent = e.message;
    } finally {
        el('run').disabled = false;
    }
});
el('save').onclick = async () => {
    el('save').disabled = true;
    try {
        const v = await api('/routing/config', {
            method: 'PUT',
            body: JSON.stringify({revision, config: JSON.parse(el('config').value)})
        });
        revision = v.revision;
        el('configMessage').textContent = `已保存，版本 ${revision}`;
    } catch (e) {
        el('configMessage').textContent = e.message;
    } finally {
        el('save').disabled = false;
    }
};
el('reload').onclick = () => loadConfig().catch(e => el('configMessage').textContent = e.message);

// ---- 批量 Check：演示环境只走选择文件的流程，不真正上传；模版 CSV 按表单字段（fieldDefs）动态生成 ----
const batchModal = el('batchModal'), batchFile = el('batchFile'), batchDrop = el('batchDrop');
const batchExtOk = f => /\.(csv|xlsx|xls)$/i.test(f.name);
const fileSizeText = n => n >= 1048576 ? `${(n / 1048576).toFixed(2)} MB` : `${(n / 1024).toFixed(1)} KB`;

function renderBatchFile() {
    const f = batchFile.files[0], ok = !!f && batchExtOk(f);
    batchDrop.classList.toggle('hasfile', ok);
    batchDrop.classList.toggle('bad', !!f && !ok);
    el('batchDropText').innerHTML = !f ? '点击选择文件，或将文件拖拽到此处'
        : ok ? `<span class="ok">✓ 已选择 ${esc(f.name)}（${fileSizeText(f.size)}）</span><br><span class="muted">点击或拖拽可重新选择</span>`
            : `<span class="bad">✕ ${esc(f.name)} · 仅支持 .csv / .xlsx / .xls</span>`;
    el('batchError').textContent = f && !ok ? '文件格式不支持，请上传 .csv / .xlsx / .xls 文件' : '';
    el('batchSubmit').disabled = !ok;
}

function openBatch() {
    batchFile.value = '';
    renderBatchFile();
    batchModal.classList.add('show');
    batchDrop.focus();
}

function closeBatch() {
    batchModal.classList.remove('show');
}

el('batchOpen').onclick = openBatch;
batchDrop.onclick = () => batchFile.click();
batchDrop.onkeydown = e => {
    if (e.key === 'Enter' || e.key === ' ') {
        e.preventDefault();
        batchFile.click();
    }
};
batchFile.onchange = renderBatchFile;
// 遮罩层内统一阻止浏览器默认的「拖入文件即打开」行为
batchModal.addEventListener('dragover', e => e.preventDefault());
batchModal.addEventListener('drop', e => e.preventDefault());
let batchDragDepth = 0;
batchDrop.addEventListener('dragenter', () => {
    if (++batchDragDepth === 1) batchDrop.classList.add('drag');
});
batchDrop.addEventListener('dragleave', () => {
    if (--batchDragDepth <= 0) {
        batchDragDepth = 0;
        batchDrop.classList.remove('drag');
    }
});
batchDrop.addEventListener('drop', e => {
    batchDragDepth = 0;
    batchDrop.classList.remove('drag');
    const f = e.dataTransfer.files[0];
    if (!f) return;
    const dt = new DataTransfer();
    dt.items.add(f);
    batchFile.files = dt.files;
    renderBatchFile();
});
batchModal.addEventListener('click', e => {
    if (e.target === batchModal || e.target.closest('#batchClose, #batchCancel')) closeBatch();
});
document.addEventListener('keydown', e => {
    if (e.key === 'Escape' && batchModal.classList.contains('show')) closeBatch();
});
el('batchSubmit').onclick = () => {
    const f = batchFile.files[0];
    if (!f || !batchExtOk(f)) return;
    closeBatch();
    el('batchStatus').textContent = `已选择 ${f.name}（${fileSizeText(f.size)}）· 当前为演示，文件不会真正上传`;
};
el('batchTemplate').onclick = () => {
    const cell = v => `"${String(v ?? '').replace(/"/g, '""')}"`;
    const rows = [fieldDefs.map(([, label]) => label), fieldDefs.map(([, , value]) => value)];
    const a = document.createElement('a');
    a.href = URL.createObjectURL(new Blob(['\uFEFF' + rows.map(r => r.map(cell).join(',')).join('\r\n')], {type: 'text/csv;charset=utf-8'}));
    a.download = 'check-template.csv';
    a.click();
    URL.revokeObjectURL(a.href);
};

function condText(n) {
    if (!n) return '—';
    if (Array.isArray(n.children) && n.children.length) return '(' + n.children.map(condText).join(n.operator === 'OR' ? ' 或 ' : ' 且 ') + ')';
    return n.field ? [n.field, operatorLabel(n.operator), String(n.value ?? '')].join(' ') : '—';
}

async function loadRulesSummary() {
    try {
        const [appetites, exclusions, approvals, c2rules, restrictions] = await Promise.all([api('/appetites'), api('/exclusions'), api('/approvals'), api('/c2/regulatory-rules'), api('/c2/restrictions')]);
        const c2on = c2rules.filter(x => x.enabled);
        el('rulesSummary').innerHTML = `
  <details open><summary>C1 准入规则 · ${appetites.filter(x => x.enabled).length}/${appetites.length} 条生效<a href="/" onclick="event.stopPropagation()">去维护 →</a></summary><div class="scroll"><table><thead><tr><th>合作方</th><th>流转类别</th><th>币种</th><th>受益行国家</th><th>准入方式</th><th>月上限 USD</th><th>状态</th></tr></thead><tbody>${appetites.map(x => `<tr><td>${esc(x.providerCode)}</td><td>${esc(x.flowCategory)}</td><td>${esc(x.currency)}</td><td>${esc(x.bankCountry)}</td><td>${esc(x.action)}</td><td>${x.monthlyCapUsd == null ? '—' : esc(x.monthlyCapUsd)}</td><td>${x.enabled ? '<span class="ok">生效</span>' : '<span class="bad">停用</span>'}</td></tr>`).join('')}</tbody></table></div><p class="muted">另有客户排除 ${exclusions.length} 条（排除记录优先于准入规则）、个案审批 ${approvals.length} 条（CASE_BY_CASE 的放行依据），均在首页维护。</p></details>
  <details open><summary>C2 监管规则 · ${c2on.length}/${c2rules.length} 条生效<a href="/c2-regulatory.html" onclick="event.stopPropagation()">去维护 →</a></summary><div class="scroll"><table><thead><tr><th>规则</th><th>币种</th><th>受益行国家</th><th>必需能力标签</th><th>状态</th></tr></thead><tbody>${c2rules.map(x => `<tr><td>${esc(x.ruleId)} · ${esc(x.ruleName)}${x.triggerCondition ? `<br><span class="muted">附加触发条件：${esc(x.triggerText)}</span>${x.triggerProblem ? ` <span class="bad" title="${esc(x.triggerProblem)}">已失效，按触发处理</span>` : ''}` : ''}</td>${x.legacy ? `<td colspan="3">旧版条件：${esc(condText(x.condition))}</td>` : `<td>${esc(x.currency)}</td><td>${esc(x.bankCountry)}</td><td>${esc(x.requirement.requiredTags.join(', '))}</td>`}<td>${x.enabled ? '<span class="ok">生效</span>' : '<span class="bad">停用</span>'}</td></tr>`).join('')}</tbody></table></div><p class="muted">另有 C2 能力标签限制 ${restrictions.length} 条（合作方维度，命中即不满足）与能力标签配置，见 C2 页面。Check 只提交表单里的交易要素：附加触发条件引用了表单之外字段的监管规则，在这里按未触发处理。</p></details>`;
    } catch (e) {
        el('rulesSummary').innerHTML = `<p class="bad">C1/C2 规则加载失败：${esc(e.message)}</p>`;
    }
}

init();
loadRulesSummary();

if (location.hash === '#configPanel') el('configPanel').open = true;
