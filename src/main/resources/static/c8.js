'use strict';
// C8 偏好规则评分页：页签切换、评分卡、试算交易表单取值、试算结果展示。评分组（草稿）编辑、校验、保存、发布、历史回放、审计
// 都在共用的 c5-score.js 里（按 window.SCORE_PAGE 参数化：规则编码 C8、接口 /c8/score-rule、SUM_MATCH、新增评分组默认「指定合作方」）。
const $ = id => document.getElementById(id), esc = value => String(value ?? '—').replace(/[&<>"']/g, ch => ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'}[ch]));
const state = {tab: 'score'};
async function api(path, options = {}) {
    const response = await fetch('/api' + path, {...options, headers: {'Content-Type': 'application/json'}});
    const body = await response.json();
    if (!response.ok) throw Error(body.error || body.message || response.statusText);
    return body;
}
const C8_TABS = {score: 'tabScore', history: 'tabHistory', audits: 'tabAudits'};
function c8ShowTab(name) {
    if (!C8_TABS[name]) return;
    state.tab = name;
    document.querySelectorAll('[data-tab]').forEach(b => b.classList.toggle('sel', b.dataset.tab === name));
    Object.keys(C8_TABS).forEach(tab => $(C8_TABS[tab]).classList.toggle('hidden', tab !== name));
    if (name === 'history') c8HistoryTabShown();
}
document.querySelectorAll('[data-tab]').forEach(b => b.onclick = () => c8ShowTab(b.dataset.tab));

// 评分卡：按当前生效的已发布版本渲染；没有已发布版本时明确提示，不展示写死的奖励分
function c8RenderScoreCards(published) {
    const box = $('scoreCards');
    if (!published || !published.rule) {
        box.innerHTML = '<div class="scorecard draft"><span>偏好评分规则</span><b style="font-size:17px">尚未发布</b><span>没有生效的 C8 评分版本：所有候选的偏好得分按 0 分处理，不剔除候选。请在「偏好评分规则」页签发布。</span></div>';
        return;
    }
    const groups = (published.rule.groups || []).filter(g => g.enabled !== false);
    box.innerHTML = `<div class="scorecard wide" style="padding:10px 17px"><span>当前生效：已发布 v${published.version} · ${esc(published.rule.matchMode)} · 累计得分上限 ${published.rule.scoreRange.max} · 未命中 0 分 · 全部启用的评分组都判断，命中的奖励分累加后封顶</span></div>`
        + groups.map(g => `<div class="scorecard"><span>${esc(g.name)}</span><b>＋${g.result.score} 分</b><span>${esc(g.groupCode)} · ${g.providerScope === 'SELECTED' ? '合作方 ' + esc((g.providerCodes || []).join('、')) : '全部合作方'}${g.condition ? '' : ' · <span class="badge warn">无条件奖励</span>'}</span></div>`).join('');
}

// 试算交易表单的取值（金额为美元等价金额）。时间留空取当前时间（服务端按决策时间取生效版本）；流转类别选「不上送」时为 null
const c8SimRequest = () => ({
    providerCode: $('scoreSimProvider').value, paymentCurrency: $('scoreSimCurrency').value,
    beneficiaryBankCountry: $('scoreSimCountry').value.trim().toUpperCase() || null,
    beneficiaryRegion: $('scoreSimRegion').value.trim().toUpperCase() || null,
    amountUsd: $('scoreSimAmount').value === '' ? null : Number($('scoreSimAmount').value),
    paymentType: $('scoreSimType').value, clientSegment: $('scoreSimSegment').value.trim(),
    flowCategory: $('scoreSimFlow').value || null,
    at: $('scoreSimAt').value ? $('scoreSimAt').value + '+08:00' : null
});
// 进入历史版本页签：标明回放会用哪笔试算交易（表单在「偏好评分规则」页签）
function c8HistoryTabShown() {
    const value = id => $(id).value.trim() || null;
    $('scoreReplayInput').textContent = `回放使用的试算交易（取自「偏好评分规则」页签右侧的表单，在这里改不了）：${$('scoreSimProvider').value} · ${value('scoreSimCurrency')} · 国家 ${value('scoreSimCountry') || '—'} · 地区 ${value('scoreSimRegion') || '—'} · ${value('scoreSimAmount')} USD · ${value('scoreSimType')} · 客户分层 ${value('scoreSimSegment') || '—'} · 流转类别 ${$('scoreSimFlow').value || '不上送'} · 模拟时间 ${value('scoreSimAt') || '当前时间'}（HKT）`;
}

const C8_STATUS = {SCORED: '已评分', NOT_PUBLISHED: '评分规则未发布', RULE_DISABLED: '评分规则已停用', ERROR: '评分出错'};
const kv = (label, value, note) => `<dt>${label}</dt><dd>${value === null || value === undefined || value === '' ? '—' : esc(value)}${note ? ` <span class="muted">${esc(note)}</span>` : ''}</dd>`;
// 试算结果：全部取自接口返回和本次上送的试算交易。每个评分组一行（编码、名称、适用合作方判断、条件结果、奖励分），
// 再给累计结果（命中规则总数、累计奖励、评分上限、封顶后得分、配置版本）。多个评分组同时命中是 C8 的累计机制，不是错误。
function c8RenderSimulation(r, input) {
    const s = r.score || {}, scored = s.status === 'SCORED' && s.score != null, d = s.details || {};
    const cap = d.cap ?? 100;
    if (s.status === 'ERROR' || s.status === 'NOT_PUBLISHED' || s.status === 'RULE_DISABLED')
        return `<div class="notice warn"><b>未评分 · ${esc(C8_STATUS[s.status] || s.status || '—')}</b><br>${esc(s.message || '')}<br><span class="muted">这是技术 / 配置问题，不按 0 分处理；请修正后重新试算。</span></div>`;
    const groups = s.groups || [], hits = groups.filter(g => g.matched === true), skipped = groups.filter(g => g.applicable === false);
    const scopeText = g => g.providerScope === 'SELECTED' ? ((g.providerCodes || []).join('、') || '（未选择）') : '全部合作方';
    const scopeLabel = g => g.applicable === false ? '<span class="badge pending">NOT_APPLICABLE</span>' : '<span class="good">MATCH</span>';
    const condLabel = g => g.applicable === false ? '—' : g.matched === true ? 'true' : g.matched === false ? 'false' : '—';
    const verdict = g => g.matched === true ? `<span class="good">命中 ＋${g.score ?? '—'}</span>` : g.applicable === false ? '<span class="muted">状态 NOT_APPLICABLE</span>' : '<span class="miss">未命中</span>';
    const in_ = r.input || input || {};
    const head = `<div class="score-result ${scored && s.score === 0 ? 'zero' : ''} compact"><span>C8 偏好评分 · ${esc(r.source || '')}</span><b>${scored ? s.score + ' 分' : '未评分'}</b><small>命中评分组 ${hits.length} 个 · 累计奖励 ${d.rawSum ?? '—'} 分 · 评分上限 ${cap}${d.capped ? ' · 已封顶' : ''} · ${s.ruleVersion == null ? '草稿（无版本号）' : '规则版本 v' + s.ruleVersion} · 仅参与打分 · 不剔除候选</small></div>`;
    const rows = groups.map(g => `<div class="gout${g.matched === true ? 'hit' : g.applicable === false ? ' skipped' : ''}"><span class="gprio">${g.priority}</span><div><b>${esc(g.name)}</b> <span class="muted">${esc(g.groupCode)}</span> · 奖励 ${g.score ?? '—'} 分 · ${verdict(g)}<br><span class="muted">适用合作方：</span>${esc(scopeText(g))} → ${scopeLabel(g)}<br><span class="muted">条件：</span>${g.expression ? `${esc(g.expression)} → ` : ''}<b>${condLabel(g)}</b>${g.note ? `<br><span class="muted">${esc(g.note)}</span>` : ''}</div></div>`).join('');
    const summary = `<div class="kvsec"><div class="kvtitle">试算交易</div><dl class="kv">${kv('合作方', in_.providerCode)}${kv('交易币种', in_.paymentCurrency)}${kv('受益行国家', in_.beneficiaryBankCountry)}${kv('受益人地区', in_.beneficiaryRegion)}${kv('交易金额 USD', in_.amountUsd)}${kv('交易类型', in_.paymentType)}${kv('客户分层', in_.clientSegment)}${kv('流转类别', in_.flowCategory)}</dl>
        <div class="kvtitle" style="margin-top:10px">累计结果</div><dl class="kv">${kv('命中规则总数', `${hits.length} 个`,`共 ${groups.length} 个启用的评分组${skipped.length ? `，其中 ${skipped.length} 个合作方不适用被跳过` : ''}`)}${kv('命中明细', hits.map(g => `${g.groupCode} ＋${g.score}`).join('；') || '—')}${kv('累计奖励分', d.rawSum ?? '—')}${kv('评分上限', cap)}${kv('最终 C8 得分', scored ? s.score : '—', d.capped ? '累计超过上限，已封顶；命中明细全部保留' : '')}${kv('配置版本', s.ruleVersion == null ? '草稿（无版本号）' : 'v' + s.ruleVersion)}${kv('未命中 / 不适用原因', groups.filter(g => g.matched !== true).map(g => `${g.groupCode}：${g.applicable === false ? '合作方不适用（NOT_APPLICABLE）' : '条件未命中'}`).join('；') || '—')}${kv('错误', '无')}</dl></div>`;
    return head + (groups.length ? `<div class="kvtitle">评分组逐组判断（${r.draft ? '当前页面草稿' : '规则 v' + s.ruleVersion}）</div>` + rows : '<div class="notice warn">这份规则里没有已启用的评分组：所有候选都得 0 分。</div>') + summary + `<div class="notice">${esc(r.note || '')}</div>`;
}

function showSimulation(containerId, html, isError) {const box = $(containerId); box.className = isError ? 'err' : ''; box.innerHTML = html;}
// 试算：结果区只认最后一次请求——旧请求晚返回时直接丢弃；请求期间按钮禁用并显示加载状态。
const simulationSeq = {};
async function runSimulation(containerId, button, path, body, requested, options) {
    const control = $(button), seq = simulationSeq[containerId] = (simulationSeq[containerId] || 0) + 1; let result, ok = false;
    control.disabled = true;
    showSimulation(containerId, '<div class="notice">计算中，请稍候…</div>', false);
    try {
        result = await api(path, {method: 'POST', body: JSON.stringify(body)});
        if (seq !== simulationSeq[containerId]) return;
        ok = true;
        showSimulation(containerId, (options && options.render)(result, requested, options && options.compact, options && options.input), false);
    } catch (error) {
        if (seq !== simulationSeq[containerId]) return;
        showSimulation(containerId, esc(error.message), true);
    } finally { if (seq === simulationSeq[containerId]) control.disabled = false; }
    if (ok && options && options.after) options.after(result);
}

// 初始化：合作方清单、币种、评分规则视图（草稿 + 已发布 + 历史）。外部链接带 provider 参数时预先选中该合作方（从合作方详情跳转）
(async () => {
    try {
        const [providers, scoreView, fieldMeta] = await Promise.all([api('/providers'), api('/c8/score-rule'), api('/field-metadata')]);
        const currencyField = (fieldMeta || []).find(f => f.fieldCode === 'paymentCurrency');
        const currencies = (currencyField && currencyField.valueOptions ? currencyField.valueOptions.split(',') : ['USD', 'CNY', 'HKD', 'EUR']);
        const regionField = (fieldMeta || []).find(f => f.fieldCode === 'beneficiaryRegion');
        if (regionField && regionField.valueOptions) $('scoreSimRegion').setAttribute('list', 'c8Regions'), document.body.insertAdjacentHTML('beforeend', `<datalist id="c8Regions">${regionField.valueOptions.split(',').map(v => `<option value="${esc(v)}">`).join('')}</datalist>`);
        const wanted = new URLSearchParams(location.search).get('provider');
        $('scoreSimProvider').innerHTML = providers.map(p => `<option value="${esc(p.code)}">${esc(p.code)} · ${esc(p.name)}</option>`).join('');
        $('scoreSimProvider').value = wanted || 'PROV-T1';
        $('scoreSimCurrency').innerHTML = currencies.map(c => `<option value="${esc(c)}">${esc(c)}</option>`).join('');
        $('scoreSimCurrency').value = 'USD';
        $('revision').textContent = `评分组草稿与已发布版本`;
        c5ScoreInit(scoreView, providers, currencies);
    } catch (error) {$('pageError').textContent = error.message;}
})();
