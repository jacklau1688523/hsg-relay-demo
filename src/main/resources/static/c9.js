'use strict';
// C9 商业协议履约评分页：页签切换、评分卡、试算输入取值、试算结果展示（全部履约元数据 + 来源 + 统计截止 + 命中评分组）、只读的商业协议与真实 MTD。
// 评分组（草稿）编辑、校验、保存、发布、历史回放、审计都在共用的 c5-score.js 里（按 window.SCORE_PAGE 参数化：规则编码 C9、接口 /c9/score-rule、FIRST_MATCH）。
const $ = id => document.getElementById(id), esc = value => String(value ?? '—').replace(/[&<>"']/g, ch => ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'}[ch]));
const state = {tab: 'score', agreements: null};
async function api(path, options = {}) {
    const response = await fetch('/api' + path, {...options, headers: {'Content-Type': 'application/json'}});
    const body = await response.json();
    if (!response.ok) throw Error(body.error || body.message || response.statusText);
    return body;
}
const C9_TABS = {score: 'tabScore', agreements: 'tabAgreements', history: 'tabHistory', audits: 'tabAudits'};
function c9ShowTab(name) {
    if (!C9_TABS[name]) return;
    state.tab = name;
    document.querySelectorAll('[data-tab]').forEach(b => b.classList.toggle('sel', b.dataset.tab === name));
    Object.keys(C9_TABS).forEach(tab => $(C9_TABS[tab]).classList.toggle('hidden', tab !== name));
    if (name === 'history') c9HistoryTabShown();
    if (name === 'agreements') c9AgreementsTabShown();
}
document.querySelectorAll('[data-tab]').forEach(b => b.onclick = () => c9ShowTab(b.dataset.tab));

// ---------- 评分卡 ----------
function c9RenderScoreCards(published) {
    const box = $('scoreCards');
    if (!published || !published.rule) {
        box.innerHTML = '<div class="scorecard draft"><span>履约评分规则</span><b style="font-size:17px">尚未发布</b><span>没有生效的 C9 评分版本：路由执行时按改造前的旧口径计分。请在「履约评分规则」页签发布。</span></div>';
        return;
    }
    const groups = (published.rule.groups || []).filter(g => g.enabled !== false);
    box.innerHTML = `<div class="scorecard wide" style="padding:10px 17px"><span>当前生效：已发布 v${published.version} · ${esc(published.rule.matchMode)} · 按顺序首个命中 · 没有命中 = 配置异常（不默认给分） · 不过滤候选</span></div>`
        + groups.map(g => `<div class="scorecard"><span>${esc(g.name)}</span><b>${g.result.score} 分</b><span>${esc(g.groupCode)} · ${g.providerScope === 'SELECTED' ? '合作方 ' + esc((g.providerCodes || []).join('、')) : '全部合作方'}${g.condition ? '' : ' · <span class="badge warn">无条件</span>'}</span></div>`).join('');
}

// ---------- 试算表单 ----------
const METRIC_TEXT = {AMOUNT: 'AMOUNT_USD · 月累计金额 USD', COUNT: 'TRANSACTION_COUNT · 月累计笔数'};
const num = v => v === '' || v == null ? null : Number(v);
// 试算输入：合作方 + 决策时间必填；目标类型 / 月度目标 / MTD 实际值为可选覆盖（只用于试算，不写入任何数据）
const c9SimRequest = () => ({
    providerCode: $('scoreSimProvider').value,
    at: $('scoreSimAt').value ? $('scoreSimAt').value + '+08:00' : null,
    targetMetric: $('scoreSimMetric').value || null,
    monthlyTarget: num($('scoreSimTarget').value),
    mtdActual: num($('scoreSimMtd').value)
});
function c9HistoryTabShown() {
    const value = id => $(id).value.trim() || null;
    $('scoreReplayInput').textContent = `回放使用的试算输入（取自「履约评分规则」页签右侧的表单，在这里改不了）：合作方 ${value('scoreSimProvider')} · 决策时间 ${value('scoreSimAt') || '当前时间'}（HKT） · 目标类型 ${METRIC_TEXT[value('scoreSimMetric')] || '按协议配置'} · 月度目标 ${value('scoreSimTarget') || '协议目标'} · MTD 实际值 ${value('scoreSimMtd') || '真实 MTD'}`;
}

// ---------- 试算结果 ----------
const C9_STATUS = {SCORED: '已评分', NOT_PUBLISHED: '评分规则未发布', RULE_DISABLED: '评分规则已停用', NOT_MATCHED: '配置异常：没有评分组命中', ERROR: '评分出错'};
const kv = (label, value, note) => `<dt>${label}</dt><dd>${value === null || value === undefined || value === '' ? '—' : esc(value)}${note ? ` <span class="muted">${esc(note)}</span>` : ''}</dd>`;
const dec = v => v == null ? '—' : String(v);
const bool = v => v === true ? 'true' : v === false ? 'false' : '—（不适用）';
const when = v => v ? String(v).replace('T', ' ').replace(/\+.*$/, '') + ' HKT' : '—';
// 全部取自接口返回：履约元数据（含来源）、统计截止时间、每个评分组的条件结果、命中评分组与得分
function c9RenderSimulation(r, input) {
    const s = r.score || {}, p = r.progress || {}, scored = s.status === 'SCORED' && s.score != null, d = s.details || {};
    const in_ = r.input || input || {};
    const meta = `<div class="kvsec"><div class="kvtitle">履约元数据（本次解析）</div><dl class="kv">
        ${kv('合作方', p.providerCode, `candidate.providerCode`)}
        ${kv('决策时间', when(p.decisionTime), `context.decisionTime · 香港 ${p.monthKey || ''}`)}
        ${kv('当月日期 / 总天数', p.daysInMonth ? `${p.dayOfMonth} / ${p.daysInMonth}` : '—', '按决策时间与 Asia/Hong_Kong 判断 28 / 29 / 30 / 31 天')}
        ${kv('c9HasMonthlyTarget', bool(p.hasMonthlyTarget), p.hasMonthlyTarget ? '' : '没有有效月度目标 → 以下字段不适用')}
        ${kv('c9TargetMetric', METRIC_TEXT[p.targetMetric] || p.targetMetric, p.hasMonthlyTarget ? '评分指标' : '')}
        ${kv('c9MonthlyTarget', dec(p.monthlyTarget), p.hasMonthlyTarget ? (p.targetSource || '') : '')}
        ${kv('c9MtdActual', dec(p.mtdActual), p.hasMonthlyTarget ? (p.mtdSource || '') : '')}
        ${kv('c9ExpectedProgress', dec(p.expectedProgress), p.hasMonthlyTarget ? '目标 × 当月日期 ÷ 当月天数（不舍入）' : '')}
        ${kv('c9TargetReached', bool(p.targetReached), 'MTD ≥ 目标')}
        ${kv('c9ProgressBehind', bool(p.progressBehind), 'MTD < 应完成进度')}
        ${kv('统计截止时间', when(p.statsCutoff), '只计入决策时间 ≤ 本次决策时间的路由决策')}
        ${kv('进度状态', p.hasMonthlyTarget ? (p.targetReached ? '目标已完成' : p.progressBehind ? '落后' : '正常') : '无有效目标')}
    </dl></div>`;
    if (s.status === 'ERROR' || s.status === 'NOT_PUBLISHED' || s.status === 'RULE_DISABLED' || s.status === 'NOT_MATCHED')
        return meta + `<div class="notice warn"><b>未评分 · ${esc(C9_STATUS[s.status] || s.status || '—')}</b><br>${esc(s.message || '')}<br><span class="muted">这是数据 / 配置问题，不按 0 / 50 / 100 中的任何一个处理；请修正后重新试算。</span></div>`;
    const groups = s.groups || [], skipped = groups.filter(g => g.applicable === false);
    const scopeText = g => g.providerScope === 'SELECTED' ? ((g.providerCodes || []).join('、') || '（未选择）') : '全部合作方';
    const condLabel = g => g.applicable === false ? '—' : g.matched === true ? 'true' : g.matched === false ? 'false' : '—';
    const verdict = g => g.matched === true ? `<span class="good">命中 ${g.score ?? '—'} 分</span>` : g.applicable === false ? '<span class="badge pending">NOT_APPLICABLE</span>' : '<span class="miss">未命中</span>';
    const head = `<div class="score-result compact"><span>C9 履约评分 · ${esc(r.source || '')}</span><b>${scored ? s.score + ' 分' : '未评分'}</b><small>命中评分组 ${esc(s.matchedGroupCode || '—')} · 规则版本 ${s.ruleVersion == null ? '草稿（无版本号）' : 'v' + s.ruleVersion} · 仅参与打分 · 不剔除候选</small></div>`;
    const rows = groups.map(g => `<div class="gout${g.matched === true ? ' hit' : g.applicable === false ? ' skipped' : ''}"><span class="gprio">${g.priority}</span><div><b>${esc(g.name)}</b> <span class="muted">${esc(g.groupCode)}</span> · 分数 ${g.score ?? '—'} · ${verdict(g)}<br><span class="muted">适用合作方：</span>${esc(scopeText(g))}<br><span class="muted">条件：</span>${g.expression ? `${esc(g.expression)} → ` : ''}<b>${condLabel(g)}</b>${g.note ? `<br><span class="muted">${esc(g.note)}</span>` : ''}</div></div>`).join('');
    const trial = `<div class="kvsec"><div class="kvtitle">试算输入</div><dl class="kv">${kv('合作方', in_.providerCode)}${kv('决策时间', in_.at ? String(in_.at).replace('T', ' ') : '当前时间（HKT）')}${kv('目标类型（覆盖）', METRIC_TEXT[in_.targetMetric] || '—（用真实数据）')}${kv('月度目标（覆盖）', in_.monthlyTarget ?? '—（用真实数据）')}${kv('MTD 实际值（覆盖）', in_.mtdActual ?? '—（用真实数据）')}${kv('数据来源', r.overridden ? '部分为试算覆盖值（未写入商业协议或 MTD）' : '全部为真实数据')}</dl></div>`;
    return head + (groups.length ? `<div class="kvtitle">评分组逐组判断（${r.draft ? '当前页面草稿' : '规则 v' + s.ruleVersion}）</div>` + rows : '<div class="notice warn">这份规则里没有已启用的评分组。</div>') + meta + trial + `<div class="notice">${esc(r.note || '')}</div>`;
}

function showSimulation(containerId, html, isError) {const box = $(containerId); box.className = isError ? 'err' : ''; box.innerHTML = html;}
// 试算：结果区只认最后一次请求；请求期间按钮禁用并显示加载状态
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

// ---------- 商业协议与真实 MTD（只读） ----------
const C9_ROW_STATUS = {SCORED: '已评分', NOT_PUBLISHED: '未发布（旧口径）', NOT_MATCHED: '配置异常：无评分组命中', ERROR: '出错', RULE_DISABLED: '已停用'};
const SELECTION = {EXPLICIT: '显式选择', SINGLE: '单一指标', AMBIGUOUS: '两种目标未选择（报错）', NONE: '无协议'};
async function c9AgreementsTabShown() {
    try {
        const listing = await api('/c9/agreements');
        state.agreements = listing;
        $('agreementsMeta').textContent = `配置版本 ${listing.revision} · ${listing.rows.length} 个合作方`;
        $('agreementsRows').innerHTML = listing.rows.map(r => `<tr><td><strong>${esc(r.provider)}</strong><br><span class="muted">${esc(r.name)}</span></td><td>${esc(METRIC_TEXT[r.targetMetric] || '—')} <span class="muted">${esc(SELECTION[r.metricSelection] || '')}</span></td><td>${r.agreements.map(a => `${a.metric === 'AMOUNT' ? '金额 ' : '笔数 '}${dec(a.monthlyTarget)}${a.metric === r.targetMetric ? ' <span class="badge">C9</span>' : ''}`).join('<br>') || '—'}</td><td>${dec(r.monthUsd)}</td><td>${dec(r.monthCount)}</td><td>${esc(r.mtdSource || '—')}<br><span class="muted">截止 ${when(r.mtdCutoff)}</span></td><td>${esc(C9_ROW_STATUS[r.c9Status] || r.c9Status || '—')}${r.c9Status === 'ERROR' ? `<br><span class="muted">${esc(r.c9Message || '')}</span>` : ''}</td><td>${r.c9Score == null ? '—' : r.c9Score + ' 分'}</td><td>${esc(r.c9ScoreGroup || '—')} ${r.c9RuleVersion == null ? '' : 'v' + r.c9RuleVersion}</td></tr>`).join('') || '<tr><td colspan="9" class="muted">暂无合作方</td></tr>';
        $('agreementsError').textContent = '';
    } catch (error) {$('agreementsError').textContent = error.message;}
}

// ---------- 初始化 ----------
(async () => {
    try {
        const [providers, scoreView] = await Promise.all([api('/providers'), api('/c9/score-rule')]);
        const wanted = new URLSearchParams(location.search).get('provider');
        $('scoreSimProvider').innerHTML = providers.map(p => `<option value="${esc(p.code)}">${esc(p.code)} · ${esc(p.name)}</option>`).join('');
        $('scoreSimProvider').value = wanted || 'PROV-T1';
        // 决策时间默认取当前香港时间（分钟精度），让试算明确是基于哪个时间点的
        const now = new Date(Date.now() + (8 * 60 + new Date().getTimezoneOffset()) * 60000);
        $('scoreSimAt').value = now.toISOString().slice(0, 16);
        $('revision').textContent = `评分组草稿与已发布版本`;
        c5ScoreInit(scoreView, providers, []);
        c9AgreementsTabShown();
    } catch (error) {$('pageError').textContent = error.message;}
})();
