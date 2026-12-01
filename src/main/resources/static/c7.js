'use strict';
const $ = id => document.getElementById(id), esc = v => String(v ?? '—').replace(/[&<>"']/g, c => ({
    '&': '&amp;',
    '<': '&lt;',
    '>': '&gt;',
    '"': '&quot;',
    "'": '&#39;'
}[c]));
const state = {revision: 0, rows: [], currencies: [], rates: {}, providers: [], resolved: {}};

async function api(path, options = {}) {
    const r = await fetch('/api' + path, {...options, headers: {'Content-Type': 'application/json'}});
    const data = await r.json();
    if (!r.ok) throw Error(data.error || data.message || `HTTP ${r.status}`);
    return data;
}

const fmt = (v, d = 2) => v == null || v === '' ? '—' : Number(v).toLocaleString('en-US', {
    minimumFractionDigits: 0,
    maximumFractionDigits: d
});
const VENUE = {NONE: '无需换汇', TREASURY: 'TREASURY · 资金部', PROVIDER: 'PROVIDER · 合作方换汇'};

function render() {
    const p = $('filterProvider').value, c = $('filterCurrency').value;
    const rows = state.rows.filter(r => (!p || r.fee.provider === p) && (!c || r.fee.currency === c));
    $('rowCount').textContent = `手续费配置行（共 ${rows.length} 行）`;
    $('rows').innerHTML = rows.map(r => {
        const f = r.fee;
        return `<tr><td>#${r.index}</td><td>${esc(f.provider)}<br><span class="muted">${esc(f.currency)}</span></td><td>${esc(f.charge)}</td><td>${esc(fmt(f.fixed))} ${esc(f.feeCurrency)}</td><td>${esc(f.rate)}</td><td>${esc(fmt(f.minimum))} / ${f.maximum == null ? '不封顶' : esc(fmt(f.maximum))}</td><td>${esc(fmt(f.cable))}</td><td>${esc(fmt(f.intermediary))}</td><td>${esc(f.feeCurrency)}</td><td><a href="/provider-detail.html?code=${encodeURIComponent(f.provider)}&tab=fees">合作方详情 ↗</a></td></tr>`;
    }).join('') || '<tr><td colspan="10">暂无符合条件的手续费行。</td></tr>';
    $('rates').innerHTML = Object.entries(state.rates).map(([k, v]) => `<span>${esc(k)}→HKD ${esc(v)}</span>`).join('');
}

const providerOptions = sel => state.providers.map(p => `<option value="${esc(p.code)}" ${p.code === sel ? 'selected' : ''}>${esc(p.code)} · ${esc(p.name)}</option>`).join('');
const currencyOptions = sel => state.currencies.map(c => `<option value="${esc(c)}" ${c === sel ? 'selected' : ''}>${esc(c)}</option>`).join('');

function apply(data) {
    state.rows = data.rows;
    state.revision = data.revision;
    state.currencies = [...data.currencies].sort();
    state.rates = data.hkdRates;
    $('revision').textContent = `配置版本 ${state.revision}`;
    $('filterProvider').innerHTML = '<option value="">全部合作方</option>' + [...new Set(data.rows.map(r => r.fee.provider))].map(p => `<option value="${esc(p)}">${esc(p)}</option>`).join('');
    $('filterCurrency').innerHTML = '<option value="">全部币种</option>' + state.currencies.map(c => `<option value="${esc(c)}">${esc(c)}</option>`).join('');
    for (const id of ['simDebit', 'simPayment']) $(id).innerHTML = currencyOptions($(id).value || 'USD');
    for (const id of ['chDebit', 'chPayment']) $(id).innerHTML = currencyOptions($(id).value || (id === 'chPayment' ? 'AUD' : 'USD'));
    $('simProvider').innerHTML = providerOptions($('simProvider').value);
    render();
}

$('filterProvider').onchange = render;
$('filterCurrency').onchange = render;
$('query').onclick = render;
$('refresh').onclick = async () => {
    try { apply(await api('/c7/fees')); $('pageError').textContent = ''; }
    catch (e) { $('pageError').textContent = e.message; }
};

function step(n, title, value, detail) {
    return `<div class="step"><span class="num">${n}</span><div><b>${esc(title)}</b><div style="margin-top:6px">${value}</div><small>${esc(detail)}</small></div></div>`;
}

function venueBlock(v, r) {
    const c = v.calculation;
    let n = 1;
    const clamp = {MIN: ' → 低于最低，按最低托底', MAX: ' → 超过最高，按最高封顶', NONE: ''}[c.clamp] || '';
    const windowLine = v.fxVenue === 'NONE' ? '无需换汇' : `窗口 ${v.window ? v.window.days.join('/') : '—'} ${v.window ? v.window.start + '–' + v.window.end : ''}${v.window && v.window.maxUsd != null ? ` · 单笔上限 ${fmt(v.window.maxUsd)} USD` : ''} ${v.windowOpen ? '<span class="ok">开放</span>' : '<span class="bad">关闭/超限</span>'}`;
    return `<div class="venue ${v.windowOpen ? '' : 'closed'}"><header><h3>${esc(VENUE[v.fxVenue] || v.fxVenue)}</h3><span class="total">HKD ${esc(fmt(c.totalHkd))}</span></header>
 ${step(n++, '外汇渠道与窗口', windowLine, esc(v.windowNote))}
 ${step(n++, '合作方手续费', `(${fmt(c.fee.fixed)} ＋ ${esc(c.fee.rate)} × ${fmt(c.amountInFeeCurrency)}) ${esc(c.fee.feeCurrency)} ＝ <b>${fmt(c.commission)} ${esc(c.fee.feeCurrency)}</b>${esc(clamp)}`, '固定费用＋百分比费率×交易金额；低于最低取最低、高于最高取最高。')}
 ${step(n++, '电报费 / 预估中间行费用', `${fmt(c.fee.cable)} ＋ ${fmt(c.fee.intermediary)} ${esc(c.fee.feeCurrency)} ＝ ${fmt(Number(c.fee.cable) + Number(c.fee.intermediary))} ${esc(c.fee.feeCurrency)}`, '两项均取自手续费配置行。')}
 ${step(n++, '换汇点差成本', `${v.fxVenue === 'NONE' ? '0（无换汇）' : `${fmt(r.amountHkd)} HKD × ${esc(v.spreadBps)}bps ÷10000 ＝ <b>${fmt(c.fxCostHkd)} HKD</b>`}`, '点差取评估时间可用窗口；非工作时段窗口含加点。')}
 ${step(n++, '折算港币合计', `手续费小计 ${fmt(c.feeSubtotalFeeCurrency)} × ${esc(state.rates[c.fee.feeCurrency] || 1)} ＋ 换汇 ${fmt(c.fxCostHkd)} ＝ <b>HKD ${fmt(c.totalHkd)}</b>`, '全部项目按 HSG 中间汇率折算港币，保留2位小数。')}
 </div>`;
}

$('simForm').onsubmit = async e => {
    e.preventDefault();
    $('simulate').disabled = true;
    try {
        const req = {
            providerCode: $('simProvider').value,
            debitCurrency: $('simDebit').value,
            paymentCurrency: $('simPayment').value,
            amount: Number($('simAmount').value),
            chargeOption: $('simCharge').value,
            at: $('at').value ? $('at').value + '+08:00' : null
        };
        const r = await api('/c7/simulate', {method: 'POST', body: JSON.stringify(req)});
        const head = `<div class="notice">交易金额折算：${fmt(r.amountHkd)} HKD / ${fmt(r.amountUsd)} USD 等价 · 配置版本 ${r.revision}</div>`;
        $('simResult').className = '';
        $('simResult').innerHTML = (r.venues.length ? r.venues.map(v => venueBlock(v, r)).join('') : `<div class="venue closed"><header><h3>无可用外汇渠道</h3></header>该货币对没有任何窗口配置，全流程路由返回 REFER <b>NO_FX_VENUE</b>。</div>`) + `<div class="notice">${esc(r.note)}</div>`;
    } catch (err) {
        $('simResult').className = 'err';
        $('simResult').textContent = err.message;
    } finally {
        $('simulate').disabled = false;
    }
};
document.querySelectorAll('[data-sample]').forEach(b => b.onclick = () => {
    const at = s => {
        $('at').value = s.slice(0, 16);
    };
    if (b.dataset.sample === 'none') {
        $('simProvider').value = 'PROV-W';
        $('simDebit').value = 'USD';
        $('simPayment').value = 'USD';
        $('simAmount').value = 10000;
        at('2026-11-20T10:00:00+08:00');
    } else if (b.dataset.sample === 'treasury') {
        $('simProvider').value = 'PROV-T1';
        $('simDebit').value = 'HKD';
        $('simPayment').value = 'USD';
        $('simAmount').value = 20000;
        at('2026-11-23T09:05:00+08:00');
    } else if (b.dataset.sample === 'weekend') {
        $('simProvider').value = 'PROV-W';
        $('simDebit').value = 'HKD';
        $('simPayment').value = 'AUD';
        $('simAmount').value = 20000;
        at('2026-11-21T14:00:00+08:00');
    } else {
        $('simProvider').value = 'PROV-T1';
        $('simDebit').value = 'HKD';
        $('simPayment').value = 'USD';
        $('simAmount').value = 20000;
        at('2026-11-21T10:00:00+08:00');
    }
});
// ================= 综合成本评分（元数据链路） =================
// 页签切换：页签只影响显示，不触发任何保存
document.querySelectorAll('.tab[data-tab]').forEach(b => b.onclick = () => {
    document.querySelectorAll('.tab[data-tab]').forEach(x => x.classList.toggle('sel', x === b));
    $('tabFees').classList.toggle('hidden', b.dataset.tab !== 'fees');
    $('tabScore').classList.toggle('hidden', b.dataset.tab !== 'score');
});

const RESOLVERS = {c7CostMetadataResolver: 'C7 成本元数据解析器', c7MinimumCostResolver: 'C7 最低成本元数据解析器', c7ScoreResolver: 'C7 得分元数据解析器'};
const SCOPE_LABEL = {CANDIDATE: 'CANDIDATE', CONTEXT: 'CONTEXT'};
let metadata = null;

function renderChain() {
    const steps = [
        {title: '合作方手续费', code: 'CANDIDATE.providerFeeHkd', detail: '固定＋费率×计费金额，最低 / 最高手续费截断，折 HKD', cls: ''},
        {title: '电报费 / 中间行费用', code: 'CANDIDATE.telegraphFeeHkd · intermediaryFeeHkd', detail: '取自同一手续费配置行，折 HKD', cls: ''},
        {title: '换汇成本', code: 'CANDIDATE.fxCostHkd', detail: '金额 HKD × 实际可用窗口点差 bps ÷ 10000', cls: ''},
        {title: '当前候选总成本', code: 'CANDIDATE.estimatedTotalCostHkd', detail: '四项之和', cls: 'phase'},
        {title: '合格候选成本集合 → 最低成本', code: 'CONTEXT.eligibleCandidateCostsHkd → minEligibleCostHkd', detail: '聚合屏障后一次聚合，仅合格候选', cls: 'context'},
        {title: '最终 C7 得分', code: 'CANDIDATE.c7CostScore', detail: '100 × 最低成本 ÷ 当前成本，2 位小数，0–100', cls: 'phase'}
    ];
    $('chain').innerHTML = steps.map((st, i) => `<div class="node ${st.cls}"><b>${esc(st.title)}</b><code>${esc(st.code)}</code><small>${esc(st.detail)}</small></div>${i < steps.length - 1 ? '<span class="arrow">→</span>' : ''}`).join('');
}

function renderMetadata() {
    if (!metadata) return;
    $('scoreMode').textContent = metadata.scoreMode;
    $('metaCount').textContent = `已登记 ${metadata.fields.length} 个字段`;
    $('metaRows').innerHTML = metadata.fields.map(f => {
        const resolved = state.resolved[f.fieldCode];
        return `<tr><td>${esc(f.fieldName)}</td><td><code class="mono">${esc(f.fieldCode)}</code></td><td><span class="tag ${f.executionScope === 'CONTEXT' ? 'ctx' : ''}">${esc(SCOPE_LABEL[f.executionScope] || f.executionScope)}</span></td>
            <td>${esc(f.dataType)}${f.elementType ? `&lt;${esc(f.elementType)}&gt;` : ''}</td><td title="${esc(f.resolverCode)}">${esc(RESOLVERS[f.resolverCode] || f.resolverCode)}<br><code class="mono">${esc(f.resolverCode)}</code></td>
            <td class="dep">${esc(f.description)}${f.dependencies && f.dependencies.length ? `<br>依赖：${f.dependencies.map(esc).join('、')}` : ''}</td>
            <td class="res">${resolved == null ? '<span class="muted">—</span>' : esc(resolved)}</td></tr>`;
    }).join('');
}

function fillResultColumn(c7) {
    state.resolved = {};
    if (!c7) return;
    const first = c7.candidates.find(x => x.eligible && x.cost) || c7.candidates.find(x => x.cost);
    if (first && first.cost) {
        const c = first.cost;
        state.resolved.providerFeeHkd = `${first.providerCode}：${c.providerFeeHkd} HKD`;
        state.resolved.telegraphFeeHkd = `${first.providerCode}：${c.telegraphFeeHkd} HKD`;
        state.resolved.intermediaryFeeHkd = `${first.providerCode}：${c.intermediaryFeeHkd} HKD`;
        state.resolved.fxCostHkd = `${first.providerCode}：${c.fxCostHkd} HKD`;
        state.resolved.estimatedTotalCostHkd = `${first.providerCode}：${c.estimatedTotalCostHkd} HKD`;
        state.resolved.c7CostScore = first.score == null ? '—' : `${first.providerCode}：${first.score}`;
    }
    state.resolved.eligibleCandidateCostsHkd = c7.minEligibleCostHkd == null ? '（无合格候选，未聚合）' : `[${c7.eligibleCandidateCostsHkd.join(', ')}]`;
    state.resolved.minEligibleCostHkd = c7.minEligibleCostHkd == null ? '（无合格候选，未聚合）' : `${c7.minEligibleCostHkd} HKD ← ${c7.minCostCandidates.join('、')}`;
}

function costRow(c, c7) {
    const k = c.c7Cost;
    const eligible = c.c7Status === 'SCORED';
    const failed = (c.checks || []).filter(x => !x.passed).map(x => x.code);
    const fees = k ? `<table class="cost-table" style="margin:0"><tbody>
        <tr><td>合作方手续费</td><td>${fmt(k.rawCommission)} ${esc(k.feeCurrency)}${k.clamp === 'MIN' ? '（最低托底）' : k.clamp === 'MAX' ? '（最高封顶）' : ''}</td><td>× ${esc(k.feeCurrencyHkdRate)}</td><td><b>${esc(k.providerFeeHkd)}</b></td></tr>
        <tr><td>电报费</td><td>${fmt(k.cable)} ${esc(k.feeCurrency)}</td><td>× ${esc(k.feeCurrencyHkdRate)}</td><td><b>${esc(k.telegraphFeeHkd)}</b></td></tr>
        <tr><td>中间行费用</td><td>${fmt(k.intermediary)} ${esc(k.feeCurrency)}</td><td>× ${esc(k.feeCurrencyHkdRate)}</td><td><b>${esc(k.intermediaryFeeHkd)}</b></td></tr>
        <tr><td>换汇成本</td><td>${k.fxSpreadBps != null && Number(k.fxSpreadBps) > 0 ? `${fmt(k.fxCostBaseHkd)} HKD × ${esc(k.fxSpreadBps)} bps` : '无需换汇'}</td><td>÷ 10000</td><td><b>${esc(k.fxCostHkd)}</b></td></tr>
        </tbody></table>` : '<span class="muted">成本不可用</span>';
    const status = {SCORED: '<span class="tag ok">合格 · 已评分</span>', NOT_ELIGIBLE: `<span class="tag bad">未通过 ${esc(failed.join(' / ') || '硬过滤')}</span>`, COST_UNAVAILABLE: '<span class="tag bad">未通过 · 成本不可用</span>'}[c.c7Status] || esc(c.c7Status);
    return `<tr class="${eligible ? 'eligible' : 'dropped'}"><td><b>${esc(c.providerCode)}</b><br><span class="muted">渠道 ${esc(VENUE[c.fxVenue] || c.fxVenue)}</span><br>${status}<br><span class="readonly-note">${esc(c.c7Message)}</span></td>
        <td>${fees}<div class="readonly-note" style="margin-top:6px">汇率：${esc(k ? k.rateSource : '—')} · 费币种 ${esc(k ? k.feeCurrency : '—')} → HKD ${esc(k ? k.feeCurrencyHkdRate : '—')} · 配置 v${esc(k ? k.configRevision : '—')}</div></td>
        <td>${k ? esc(k.fxBasis) : '—'}</td>
        <td><b>${k ? esc(k.estimatedTotalCostHkd) : '—'}</b> HKD<br><span class="readonly-note">estimatedTotalCostHkd</span></td>
        <td>${c.c7Score == null ? '—' : `<b style="font-size:15px;color:#1a56db">${esc(c.c7Score)}</b>`}<br><span class="readonly-note">c7CostScore</span></td></tr>`;
}

function renderChainResult(r) {
    const c7 = r.c7;
    if (!c7) { $('chainResult').innerHTML = '<div class="err">本次结果没有 C7 汇总。</div>'; return; }
    fillResultColumn(c7);
    renderMetadata();
    const phaseHtml = c7.phases.map(p => `<div>• ${esc(p)}</div>`).join('');
    const ctx = c7.minEligibleCostHkd == null
        ? '<span class="muted">没有合格候选：未聚合、不评分，路由走现有 REFER 流程。</span>'
        : `<div class="kv"><span class="k">CONTEXT.eligibleCandidateCostsHkd</span><code class="mono">[${esc(c7.eligibleCandidateCostsHkd.join(', '))}]</code>
           <span class="k">CONTEXT.minEligibleCostHkd</span><div><code class="mono">${esc(c7.minEligibleCostHkd)}</code> HKD &nbsp;<span class="tag ctx">来源：${esc(c7.minCostCandidates.join('、'))}</span></div></div>`;
    const ranked = r.route ? `<div class="notice">路由结果 <b>${esc(r.result)}</b>${r.route ? `：${esc(r.route.providerCode)}（综合评分 ${esc(r.route.totalScore)}，其中 C7 = ${esc(r.route.scores && r.route.scores.C7)}）` : ''}${r.reasonCode ? ` · ${esc(r.reasonCode)}` : ''}</div>` : `<div class="notice">路由结果 <b>${esc(r.result)}</b>${r.reasonCode ? ` · ${esc(r.reasonCode)}` : ''}</div>`;
    $('chainResult').innerHTML = ranked + `<div class="rulebar"><h2 style="margin:0">阶段记录</h2><span class="muted">评分模式 ${esc(c7.scoreMode)} · 配置版本 ${esc(r.configRevision)} · 决策 ${esc(r.decisionId)}</span></div><div class="readonly-note">${phaseHtml}</div>
        <div class="rulebar" style="margin-top:14px"><h2 style="margin:0">CONTEXT 聚合结果</h2></div>${ctx}
        <div class="rulebar" style="margin-top:14px"><h2 style="margin:0">逐候选成本与得分</h2><span class="muted">四项费用均保留原币金额与换算依据；全部按同一份配置快照与 HSG 中间汇率计算</span></div>
        <div class="tablewrap"><table class="cost-table"><thead><tr><th>候选 / C7 状态</th><th>四项费用（原币 → HKD）</th><th>HSG 汇率来源 / 点差依据</th><th>总成本</th><th>C7 得分</th></tr></thead>
        <tbody>${c7.candidates.map(c => costRow(c, c7)).join('')}</tbody></table></div>
        <div class="notice">试算只读：未保存决策记录，未修改正式交易或配置。</div>`;
}

$('chainForm').onsubmit = async e => {
    e.preventDefault();
    $('chainRun').disabled = true;
    try {
        const at = $('chAt').value ? `${$('chAt').value}+08:00` : null;
        const req = {
            paymentId: 'C7-PREVIEW', clientId: $('chClient').value.trim(), debitCurrency: $('chDebit').value, paymentCurrency: $('chPayment').value,
            amount: Number($('chAmount').value), beneficiaryBankCountry: $('chCountry').value.trim(), beneficiaryAddressCountry: $('chCountry').value.trim(),
            beneficiaryBankBic: $('chBic').value.trim(), chargeOption: $('chCharge').value, orderingCountry: 'HK', clientCountry: 'HK',
            directorUboNationalities: [], paymentType: $('chType').value, clientSegment: $('chSegment').value,
            requestedValueDate: $('chValueDate').value || null, at
        };
        const r = await api('/c7/simulate-chain', {method: 'POST', body: JSON.stringify(req)});
        $('chainError').textContent = '';
        renderChainResult(r);
    } catch (err) {
        $('chainError').textContent = err.message;
    } finally {
        $('chainRun').disabled = false;
    }
};
document.querySelectorAll('[data-chain-sample]').forEach(b => b.onclick = () => {
    if (b.dataset.chainSample === 'none') {
        $('chDebit').value = 'USD'; $('chPayment').value = 'USD'; $('chAmount').value = 10000; $('chAt').value = '2026-11-20T10:00:00';
    } else if (b.dataset.chainSample === 'fx') {
        $('chDebit').value = 'USD'; $('chPayment').value = 'AUD'; $('chAmount').value = 10000; $('chAt').value = '2026-11-20T10:00:00';
    } else {
        $('chDebit').value = 'HKD'; $('chPayment').value = 'AUD'; $('chAmount').value = 20000; $('chAt').value = '2026-11-21T14:00:00';
    }
});
renderChain();
(async () => {
    try { metadata = await api('/c7/metadata'); renderMetadata(); }
    catch (e) { $('pageError').textContent = e.message; }
})();

(async () => {
    try {
        const [providers, data] = await Promise.all([api('/providers'), api('/c7/fees')]);
        state.providers = providers;
        apply(data);
    } catch (e) {
        $('pageError').textContent = e.message;
    }
})();
