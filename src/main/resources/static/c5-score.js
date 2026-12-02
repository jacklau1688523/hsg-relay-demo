'use strict';
// 评分规则页签（C5 速度评分 / C8 偏好评分共用）：左侧评分组（草稿）编辑、校验、保存草稿、发布；右侧模拟试算与结果。历史版本回放、审计在各自的页签。
// 页面只编辑「草稿」；已发布版本不可修改。分数和条件是否合法以服务端校验为准。
// providers：合作方管理接口返回的全部合作方（评分组「适用合作方」的候选清单；含未上线的合作方）
// 规则编码、接口路径、匹配方式、文案等由页面在加载本文件前通过 window.SCORE_PAGE 指定；不指定时即 C5 的取值（行为与改造前一致）。
const PAGE = Object.assign({
    ruleCode: 'C5', base: '/c5/score-rule', matchMode: 'FIRST_MATCH', modeText: '首个命中 FIRST_MATCH',
    groupPrefix: 'C5-GROUP', defaultScope: 'ALL', newGroupScore: 50, scoreLabel: '分数', ruleName: 'C5',
    publishedNotice: '还没有已发布的评分规则：C5 对所有候选都标记为「评分规则未发布」，不给分，也不剔除候选。',
    simFields: ['scoreSimProvider', 'scoreSimCurrency', 'scoreSimCountry', 'scoreSimRegion', 'scoreSimBic', 'scoreSimCharge', 'scoreSimAt', 'scoreSimRequested'],
    simRequest: () => simRequest('scoreSim', 'scoreSimAt', 'scoreSimRequested'), showTab: name => c5ShowTab(name),
    emptyNotice: '草稿里没有评分组。发布前至少需要一个已启用的评分组，否则所有候选都得不到分数。',
    render: null, cards: published => {if (typeof c5RenderScoreCards === 'function') c5RenderScoreCards(published);}
}, window.SCORE_PAGE || {});
const score = {view: null, fields: [], catalog: {functions: [], paths: []}, entries: [], seq: 0, publishers: [], dirty: false, busy: false, providers: []};
// 试算结果的状态。表单和结果在 DOM 里各只有一份，这里只记录「当前显示的结果是按什么算出来的」：
//   key     结果对应的「试算输入 + 评分规则」指纹；之后输入或草稿有改动，指纹对不上即为过期（需要重新试算）
//   replay  这份结果是不是历史版本回放（回放只看试算输入，不看草稿）；version = 回放的版本号
// 正在计算 / 没有结果时 key 为空；加载状态由 runSimulation 负责（按钮禁用 + 结果区提示）。
const sim = {key: null, stale: false, replay: false, version: null};
const CODE = /^[A-Za-z0-9][A-Za-z0-9_-]{1,63}$/;
const publishedRule = () => (score.view && score.view.published ? score.view.published.rule : null) || {groups: [], scoreRange: {min: 0, max: 100}};
const scoreRange = () => publishedRule().scoreRange || {min: 0, max: 100};

// ---------- 草稿 ↔ 页面 ----------
function scoreReadDraft() {
    const source = score.view && score.view.draft && score.view.draft.rule ? score.view.draft.rule : publishedRule();
    score.entries = ((source && source.groups) || []).map(g => ({key: ++score.seq, data: JSON.parse(JSON.stringify(g))}));
}
// 页面上的评分组 → 提交给服务端的规则 JSON。priority 就是卡片顺序（从 1 开始）；草稿不带 version
function scoreRuleJson() {
    return {
        ruleCode: PAGE.ruleCode, ruleType: 'SCORE', matchMode: PAGE.matchMode, scoreRange: scoreRange(), enabled: true,
        groups: score.entries.map((entry, index) => {
            const g = entry.data;
            return {
                groupCode: String(g.groupCode || '').trim(), name: String(g.name || '').trim(), priority: index + 1,
                condition: entry.editor ? entry.editor.get() : g.condition,
                result: {type: 'SCORE', score: Number(g.result.score)}, enabled: g.enabled !== false,
                // 适用合作方：ALL 不维护清单（提交空数组）；SELECTED 提交勾选的合作方编码
                providerScope: g.providerScope === 'SELECTED' ? 'SELECTED' : 'ALL',
                providerCodes: g.providerScope === 'SELECTED' ? scoreProviderCodes(g) : []
            };
        })
    };
}
// ---------- 适用合作方 ----------
// 评分组里勾选的合作方编码：去掉空白、去重，保持勾选顺序
function scoreProviderCodes(g) {
    return [...new Set((Array.isArray(g.providerCodes) ? g.providerCodes : []).map(c => String(c || '').trim()).filter(Boolean))];
}
const scoreProviderName = code => {const p = score.providers.find(x => x.code === code); return p ? p.name : '';};
// 旧配置没有 providerScope：按全部合作方处理（与服务端一致）
const scoreScopeOf = g => g.providerScope === 'SELECTED' ? 'SELECTED' : 'ALL';
// 评分组卡片上的「适用合作方」区块：全部合作方 / 指定合作方（复选框清单样式同 C2 监管能力标签）；每个评分组独立维护
function scoreProviderBlock(entry) {
    const g = entry.data, selected = scoreScopeOf(g) === 'SELECTED', codes = scoreProviderCodes(g), name = `pscope-${entry.key}`;
    return `<div class="pscope-title">适用合作方</div>
    <div class="pscope-modes">
        <label class="gcheck"><input type="radio" name="${name}" data-g="providerScope" value="ALL" ${selected ? '' : 'checked'}> 全部合作方</label>
        <label class="gcheck"><input type="radio" name="${name}" data-g="providerScope" value="SELECTED" ${selected ? 'checked' : ''}> 指定合作方</label>
    </div>
    ${selected ? `<div class="pscope-tools"><input type="search" data-pscope-search placeholder="搜索合作方编码或名称" value="${esc(entry.providerSearch || '')}" aria-label="搜索合作方">
        <span class="muted" data-pscope-count></span>
        <button type="button" class="btn secondary tiny" data-pscope-act="all">全选</button>
        <button type="button" class="btn secondary tiny" data-pscope-act="none">清空</button></div>
    <div class="tag-grid" data-pscope-list></div>
    <div class="muted" data-pscope-note></div>` : '<div class="muted">全部合作方都适用：评分时直接判断条件。</div>'}`;
}
// 复选框清单：合作方按接口顺序；草稿 / 历史版本里有、但合作方管理里已删除的编码单独列在最后并标明「已删除」（编码保留，可取消勾选）
function scoreProviderList(entry) {
    const codes = scoreProviderCodes(entry.data), search = String(entry.providerSearch || '').trim().toLowerCase();
    const known = score.providers.filter(p => !search || p.code.toLowerCase().includes(search) || String(p.name || '').toLowerCase().includes(search));
    const stale = codes.filter(c => !score.providers.some(p => p.code === c));
    const item = (code, label, note) => `<label class="tagcheck${note ? ' stale' : ''}" ${note ? `title="${esc(note)}"` : ''}><input type="checkbox" data-provider="${esc(code)}" ${codes.includes(code) ? 'checked' : ''}>${label}</label>`;
    const label = p => `${esc(p.code)} · ${esc(p.name)}${p.status && p.status !== 'LIVE' ? ` <span class="badge pending">${esc(p.status)}</span>` : ''}`;
    const box = entry.el.querySelector('[data-pscope-list]');
    if (!box) return;
    box.innerHTML = known.map(p => item(p.code, label(p))).join('') + stale.map(c => item(c, `${esc(c)} <span class="badge warn">已删除</span>`, '该合作方已不在合作方管理里；编码保留在草稿 / 历史版本中，发布前请取消勾选或重新选择')).join('')
        || '<span class="muted">没有匹配的合作方</span>';
    const count = entry.el.querySelector('[data-pscope-count]');
    if (count) count.textContent = `已选 ${codes.length} / ${score.providers.length}`;
    const note = entry.el.querySelector('[data-pscope-note]');
    if (note) {
        const missing = codes.filter(c => !score.providers.some(p => p.code === c));
        note.textContent = !codes.length ? '指定合作方至少选择一个；不勾选任何合作方不能保存、校验和发布。'
            : missing.length ? `已删除的合作方：${missing.join('、')}。编码保留在配置里；发布前请取消勾选，否则校验不通过。` : '';
    }
}
function scoreRenderProviderBlock(entry) {
    const box = entry.el.querySelector('[data-pscope]');
    box.innerHTML = scoreProviderBlock(entry);
    if (scoreScopeOf(entry.data) === 'SELECTED') scoreProviderList(entry);
}
// 历史版本 / 已发布表格用的文本
const scoreProviderText = g => g.providerScope === 'SELECTED' ? ((g.providerCodes || []).join('、') || '（未选择）') : '全部合作方';

// 页面与「已保存的草稿」是否有差别（同一套整理规则：按优先级排序、不带 version、只比较业务字段）
function canonical(value) {
    if (Array.isArray(value)) return '[' + value.map(canonical).join(',') + ']';
    if (!value || typeof value !== 'object') return JSON.stringify(value) ?? 'null';
    return '{' + Object.keys(value).filter(k => k !== 'version' && k !== 'priority').sort()
        .map(k => JSON.stringify(k) + ':' + canonical(value[k])).join(',') + '}';
}
function scoreDirty() {
    const saved = score.view && score.view.draft ? score.view.draft.rule : null;
    return !saved || canonical(scoreRuleJson()) !== canonical(saved);
}
function scoreMarkDirty() {
    score.dirty = scoreDirty();
    $('scoreState').innerHTML = score.dirty ? '<span class="badge warn">有未保存的修改</span>'
        : score.view && score.view.draftChanged ? '<span class="badge warn">草稿未发布</span>' : '<span class="badge">草稿与已发布一致</span>';
    scoreSimStaleCheck();     // 评分组一改，按旧规则算出的试算结果就过期了
}

// ---------- 试算结果：过期标记 ----------
const SIM_FIELDS = PAGE.simFields;
const scoreSimNowKey = () => SIM_FIELDS.map(id => $(id).value.trim()).join('|') + (sim.replay ? '' : canonical(scoreRuleJson()));
// 出结果之后试算输入或评分草稿改过 → 旧结果变淡并提示「需要重新试算」，避免被当成当前配置的结果
function scoreSimStaleCheck() {
    sim.stale = sim.key !== null && sim.key !== scoreSimNowKey();
    $('scoreSimStale').classList.toggle('hidden', !sim.stale);
    $('scoreSimResult').classList.toggle('stale', sim.stale);
}
// 结果被清空或开始新一次试算：先忘掉旧结果对应的指纹
const scoreSimForget = () => {sim.key = null; scoreSimStaleCheck();};
// 结果面板在视口内露出的高度不足 240px 时才滚动：桌面双栏时右栏吸顶，只在右栏内部把结果滚到栏顶（表单仍在上方，往上滚即可回去）；窄屏单栏时滚页面
function scoreScrollTo(id) {
    const box = $(id).getBoundingClientRect();
    if (box.top < 0 || innerHeight - Math.max(box.top, 0) < 240) $(id).scrollIntoView({block: 'start', behavior: 'smooth'});
}
// 出结果之后：刷新过期标记并把结果滚到可见位置
const scoreSimShown = () => {scoreSimStaleCheck(); scoreScrollTo('scoreSimPanel');};

// ---------- 渲染 ----------
// 卡片上的标识：与已发布版本里的同一个评分组比较（新增 / 已修改 / 一致）
const scoreTagText = g => {
    const published = publishedRule().groups.find(p => p.groupCode === g.groupCode);
    return !published ? '新增组 · 草稿' : canonical(g) === canonical(published) ? '与已发布一致' : '草稿已修改';
};
const scoreTag = g => `<span data-roletag="1" class="badge${scoreTagText(g) === '与已发布一致' ? '' : ' warn'}">${scoreTagText(g)}</span>`;
function scoreCard(entry, index) {
    const g = entry.data, tag = scoreTag(g);
    const range = scoreRange();
    return `<div class="groupcard${scoreTagText(g) === '草稿已修改' ? ' changed' : ''}${g.enabled === false ? ' off' : ''}" data-key="${entry.key}">
    <div class="ghead">
        <span class="gprio">${index + 1}</span>
        <div class="field"><label>评分组编码</label><input aria-label="评分组编码" value="${esc(g.groupCode)}" maxlength="64" data-g="groupCode" ${scoreTagText(g) !== '新增组 · 草稿' ? 'readonly title="已发布的评分组以编码对应各版本，编码不可改"' : ''}></div>
        <div class="field"><label>评分组名称</label><input aria-label="评分组名称" value="${esc(g.name)}" maxlength="80" data-g="name"></div>
        <div class="field gscore"><label>${PAGE.scoreLabel}（${range.min}–${range.max}）</label><input aria-label="${PAGE.scoreLabel}" type="number" min="${range.min}" max="${range.max}" step="1" value="${esc(g.result.score)}" data-g="score"></div>
        <label class="gcheck"><input type="checkbox" data-g="enabled" ${g.enabled !== false ? 'checked' : ''}> 启用</label>
        ${tag}
        <div class="gtools">
            <button type="button" class="btn secondary tiny" data-card="up" ${index === 0 ? 'disabled' : ''} aria-label="上移">↑</button>
            <button type="button" class="btn secondary tiny" data-card="down" ${index === score.entries.length - 1 ? 'disabled' : ''} aria-label="下移">↓</button>
            <button type="button" class="btn secondary tiny" data-card="copy" title="复制评分组：条件、分数和适用合作方一并复制到新评分组">复制</button>
            <button type="button" class="btn secondary tiny" data-card="remove">删除</button>
        </div>
    </div>
    <div class="pscope" data-pscope></div>
    <div class="cond"></div>
    <div class="muted">可读条件：<span data-summary="1"></span></div>
</div>`;
}
// 卡片标识随编辑即时更新：与已发布一致 / 草稿已修改 / 新增组（不需要重绘整张卡片）
const scoreSetTag = entry => {
    entry.el.querySelector('[data-roletag]').outerHTML = scoreTag(entry.data);
    entry.el.classList.toggle('changed', scoreTagText(entry.data) === '草稿已修改');
};
function scoreRenderGroups() {
    $('scoreGroups').innerHTML = score.entries.map(scoreCard).join('') || `<div class="notice warn">${esc(PAGE.emptyNotice)}</div>`;
    score.entries.forEach((entry, index) => {
        entry.el = $('scoreGroups').children[index];
        entry.providerSearch = '';
        entry.setTag = () => scoreSetTag(entry);
        scoreRenderProviderBlock(entry);
        entry.editor = createConditionEditor({
            container: entry.el.querySelector('.cond'), ruleCode: PAGE.ruleCode, fields: score.fields, catalog: score.catalog,
            onChange: () => {
                entry.data.condition = entry.editor.get();          // 条件树的改动随时写回评分组
                entry.el.querySelector('[data-summary]').textContent = entry.editor.summary();
                entry.setTag();
                scoreMarkDirty();
            }
        });
        entry.editor.set(entry.data.condition);
    });
    // 草稿里删掉的已发布评分组单独列出，避免以为「删除」会改动已发布版本
    const removed = publishedRule().groups.filter(p => p.enabled !== false && !score.entries.some(e => e.data.groupCode === p.groupCode));
    if (removed.length) $('scoreGroups').insertAdjacentHTML('beforeend', `<div class="notice warn">草稿中已删除：${removed.map(p => esc(p.name) + '（' + esc(p.groupCode) + '）').join('、')}。只影响草稿；已发布版本不变，发布新版本后才生效。</div>`);
    scoreMarkDirty();
}
function scoreRenderState() {
    const v = score.view;
    if (!v) return;
    const p = v.published;
    $('scoreMeta').textContent = `${v.ruleType} · ${PAGE.modeText}`;
    $('scoreEffective').textContent = p ? `v${p.version} · 生效自 ${esc(p.effectiveFrom ? p.effectiveFrom.replace('T', ' ') : '—')}${v.publishedAhead ? '（尚未到生效时间）' : ''}` : '尚无已发布版本';
    const rows = (rule, draft) => (rule.groups || []).map(g => `<tr class="${g.enabled === false ? 'muted' : ''}"><td class="num">${g.priority}</td><td><strong>${esc(g.name)}</strong><br><span class="muted">${esc(g.groupCode)}</span></td><td>${esc(scoreText(g.condition))}</td><td class="num">${g.result ? g.result.score : '—'}</td><td>${esc(scoreProviderText(g))}</td><td>${g.enabled === false ? '停用' : '启用'}</td></tr>`).join('');
    $('scorePublished').innerHTML = p ? `<div class="tablewrap"><table><thead><tr><th>优先级</th><th>评分组</th><th>条件</th><th>分数</th><th>适用合作方</th><th>状态</th></tr></thead><tbody>${rows(p.rule)}</tbody></table></div>` : `<div class="notice">${esc(PAGE.publishedNotice)}</div>`;
    $('scoreHistory').innerHTML = (v.history || []).map(h => `<tr><td>v${h.version}</td><td>${esc(h.effectiveFrom ? h.effectiveFrom.replace('T', ' ') : '—')}</td><td>${esc(h.publishedAt ? h.publishedAt.replace('T', ' ') : '—')}<br>${esc(h.publishedBy || '—')}</td><td>${(h.groups || []).map(g => `${esc(g.name)} <b>${g.score}</b>分${g.enabled ? '' : '（停用）'}<br><span class="muted">合作方：${esc(g.providerScope === 'SELECTED' ? (g.providerCodes || []).join('、') : '全部')}</span>`).join('<br>')}</td><td>${esc(h.note || '—')}</td><td data-sim="C5 C8 C9"><button type="button" class="btn secondary tiny" data-replay="${h.version}">用此版本回放</button></td></tr>`).join('') || '<tr><td colspan="6" class="muted">暂无历史版本</td></tr>';
}
// 只读展示用的条件文本（不依赖编辑器）
function scoreText(node) {
    if (!node) return '—';
    const field = score.fields.find(f => f.fieldCode === node.field);
    if (Array.isArray(node.children)) return `(${node.children.map(scoreText).join(node.logic === 'OR' ? ' 或 ' : ' 且 ')})`;
    if (node.functionCode) return `${node.functionCode}(${Object.keys(node.arguments || {}).map(k => `${k}=${node.arguments[k]}`).join(', ')}) ${operatorLabel(node.operator)} ${node.value ?? ''}`;
    return `${field ? field.fieldName : node.field || '—'} ${operatorLabel(node.operator)} ${node.value ?? ''}`;
}
async function scoreLoadAudits() {
    try {
        const audits = await api(PAGE.base + '/audits');
        $('scoreAudits').innerHTML = audits.map(a => `<tr><td>${esc(a.operatedAt.replace('T', ' '))}</td><td>${a.operation === 'PUBLISH' ? '发布' : '保存草稿'}</td><td>${esc(a.operator)}</td><td>${esc(a.version)}</td></tr>`).join('') || '<tr><td colspan="4" class="muted">暂无操作记录</td></tr>';
    } catch (error) {$('scoreAudits').innerHTML = `<tr><td colspan="4" class="err">${esc(error.message)}</td></tr>`;}
}
function scoreApplyView(view) {
    score.view = view;
    scoreReadDraft();
    scoreRenderGroups();
    scoreRenderState();
    PAGE.cards(view.published);
    scoreLoadAudits();
}

// ---------- 页面级检查（服务端校验仍为准） ----------
function scorePageErrors() {
    const errors = [], range = scoreRange(), seen = new Set();
    if (!score.entries.length) errors.push('至少需要一个评分组');
    score.entries.forEach((entry, index) => {
        const g = entry.data, label = `第 ${index + 1} 个评分组`;
        if (!CODE.test(String(g.groupCode || '').trim())) errors.push(`${label}：编码需为 2–64 位字母、数字、_ 或 -`);
        if (seen.has(g.groupCode)) errors.push(`${label}：编码 ${g.groupCode} 重复`);
        seen.add(g.groupCode);
        if (!String(g.name || '').trim()) errors.push(`${label}：名称不能为空`);
        const value = Number(g.result.score);
        if (g.result.score === '' || g.result.score === null || !Number.isInteger(value) || value < range.min || value > range.max)
            errors.push(`${label}：${PAGE.scoreLabel}必须是 ${range.min}–${range.max} 的整数`);
        if (entry.editor && !entry.editor.isValid()) errors.push(`${label}：条件里有未选择的字段、已停用的函数或未填写的必填参数`);
        if (scoreScopeOf(g) === 'SELECTED') {
            const codes = scoreProviderCodes(g);
            if (!codes.length) errors.push(`${label}：适用合作方选择了「指定合作方」，至少选择一个合作方`);
            const missing = codes.filter(c => !score.providers.some(p => p.code === c));
            if (missing.length) errors.push(`${label}：适用合作方里有已删除的合作方 ${missing.join('、')}，请取消勾选或重新选择`);
        }
    });
    return errors;
}
function scoreOperator() {
    const who = $('scoreOperator').value.trim();
    if (!who) throw Error('请填写操作人：保存草稿和发布都必须记录操作人');
    return who;
}
function scoreCheckHtml(check) {
    const list = (items, cls) => items.map(x => `<div class="${cls}">• ${esc(x)}</div>`).join('');
    const s = check.summary || {};
    const hits = Object.keys(s.groupHits || {}).map(k => `${k}：${s.groupHits[k]} 种`).join('、');
    return `${check.errors.length ? `<div class="err">${list(check.errors, '')}</div>` : '<div class="good">校验通过：没有阻断发布的错误。</div>'}
        ${check.warnings.length ? `<div class="notice warn"><b>提示（发布前需确认）</b>${list(check.warnings, '')}</div>` : ''}
        <div class="muted">按可枚举的取值组合检查了 ${s.probeCombinations ?? '—'} 种情况；各评分组命中次数：${esc(hits || '—')}。
            ${s.unverifiableGroups && s.unverifiableGroups.length ? `无法穷举验证的评分组：${esc(s.unverifiableGroups.join('、'))}，请用模拟试算确认它们能命中。` : ''}</div>`;
}
function scoreShowCheck(html) {$('scoreCheck').innerHTML = html;}

// ---------- 操作 ----------
async function scoreValidate() {
    const errors = scorePageErrors();
    if (errors.length) {scoreShowCheck(`<div class="err">${errors.map(e => '• ' + esc(e)).join('<br>')}</div>`); return null;}
    const check = await api(PAGE.base + '/validate', {method: 'POST', body: JSON.stringify(scoreRuleJson())});
    scoreShowCheck(scoreCheckHtml(check));
    return check;
}
$('scoreValidate').onclick = async () => {
    try {await scoreValidate();} catch (error) {scoreShowCheck(`<div class="err">${esc(error.message)}</div>`);}
};
$('scoreAdd').onclick = () => {
    if (score.entries.length >= 20) {scoreShowCheck('<div class="err">评分组最多 20 个</div>'); return;}
    let n = score.entries.length + 1, code = `${PAGE.groupPrefix}-${n}`;
    const taken = new Set(score.entries.map(e => e.data.groupCode));
    while (taken.has(code)) code = `${PAGE.groupPrefix}-${++n}`;
    // 新增评分组默认的适用合作方由页面配置：C5 为全部合作方（与改造前一致）；C8 为「指定合作方」，避免误把奖励应用到全部合作方
    score.entries.push({key: ++score.seq, data: {groupCode: code, name: '新评分组', priority: score.entries.length + 1, condition: null, result: {type: 'SCORE', score: PAGE.newGroupScore}, enabled: true, providerScope: PAGE.defaultScope, providerCodes: []}});
    scoreRenderGroups();
    $('scoreGroups').children[score.entries.length - 1].scrollIntoView({block: 'center', behavior: 'smooth'});
};
$('scoreGroups').addEventListener('click', event => {
    // 适用合作方的「全选 / 清空」：全选只选当前搜索结果里的合作方，清空去掉全部勾选（之后由页面检查提示至少选一个）
    const scopeButton = event.target.closest('[data-pscope-act]');
    if (scopeButton) {
        const entry = score.entries.find(e => e.el && e.el.contains(scopeButton));
        if (!entry) return;
        if (scopeButton.dataset.pscopeAct === 'all') {
            const search = String(entry.providerSearch || '').trim().toLowerCase();
            entry.data.providerCodes = [...new Set([...scoreProviderCodes(entry.data), ...score.providers.filter(p => !search || p.code.toLowerCase().includes(search) || String(p.name || '').toLowerCase().includes(search)).map(p => p.code)])];
        } else entry.data.providerCodes = [];
        scoreProviderList(entry);
        scoreMarkDirty();
        return;
    }
    // 只处理卡片自己的按钮（data-card）；条件编辑器内部的按钮用 data-act，由编辑器自己处理，这里不碰
    const button = event.target.closest('[data-card]');
    if (!button) return;
    const card = event.target.closest('[data-key]'), index = score.entries.findIndex(e => String(e.key) === card.dataset.key);
    if (index < 0) return;
    const act = button.dataset.card;
    if (act === 'remove') {
        const name = score.entries[index].data.name;
        if (!confirm(`从草稿删除评分组「${name}」？\n只影响草稿；已发布版本不变。`)) return;
        score.entries.splice(index, 1);
    } else if (act === 'copy') {
        // 复制评分组：条件、分数、启用状态和适用合作方一并复制；编码另起一个（编码唯一），名称加「（副本）」
        const source = score.entries[index].data, copy = JSON.parse(JSON.stringify(source));
        const taken = new Set(score.entries.map(e => e.data.groupCode));
        let n = 1, base = String(source.groupCode || '').slice(0, 56);
        while (taken.has(`${base}-COPY${n > 1 ? n : ''}`)) n++;
        copy.groupCode = `${base}-COPY${n > 1 ? n : ''}`.slice(0, 64);
        copy.name = `${source.name}（副本）`.slice(0, 80);
        score.entries.splice(index + 1, 0, {key: ++score.seq, data: copy, providerSearch: ''});
    } else if (act === 'up' && index > 0) score.entries.splice(index - 1, 0, score.entries.splice(index, 1)[0]);
    else if (act === 'down' && index < score.entries.length - 1) score.entries.splice(index + 1, 0, score.entries.splice(index, 1)[0]);
    else return;
    scoreRenderGroups();
});
// 评分组卡片上的输入（编码 / 名称 / 分数 / 启用）：只更新数据不重绘，输入框不会失焦
const scoreEdit = event => {
    // 适用合作方的复选框 / 搜索框没有 data-g，用 data-provider / data-pscope-search 识别，统一按 data-g 处理
    const control = event.target.closest('[data-g], [data-provider], [data-pscope-search]');
    if (!control) return;
    const entry = score.entries.find(e => String(e.key) === event.target.closest('[data-key]').dataset.key);
    if (!entry) return;
    if (!control.dataset.g) control.dataset.g = control.hasAttribute('data-provider') ? 'provider' : control.hasAttribute('data-pscope-search') ? 'providerSearch' : '';
    const key = control.dataset.g;
    if (!key) return;
    if (key === 'enabled') entry.data.enabled = control.checked;
    else if (key === 'score') entry.data.result.score = control.value === '' ? '' : Number(control.value);
    else if (key === 'providerScope') {
        // 全部 / 指定：切换模式时保留已勾选的合作方（切回全部后清单不提交），只重绘本卡片的适用合作方区块
        entry.data.providerScope = control.value;
        entry.providerSearch = '';
        scoreRenderProviderBlock(entry);
    } else if (key === 'provider') {
        const codes = scoreProviderCodes(entry.data), code = control.dataset.provider;
        entry.data.providerCodes = control.checked ? [...codes, code] : codes.filter(c => c !== code);
        scoreProviderList(entry);
    } else if (key === 'providerSearch') {
        entry.providerSearch = control.value;
        scoreProviderList(entry);     // 只重绘清单，搜索框不失焦
    } else entry.data[key] = control.value;
    entry.el.classList.toggle('off', entry.data.enabled === false);
    entry.setTag();
    scoreMarkDirty();
};
$('scoreGroups').addEventListener('input', scoreEdit);
$('scoreGroups').addEventListener('change', scoreEdit);     // 复选框在部分浏览器只触发 change
// 「模拟试算」按钮（评分组下方）提交右栏的试算表单：按钮本身不是 submit 类型。表单有没填完整的项时滚到表单
$('scoreSimulate').onclick = () => {
    if (!$('scoreSimForm').reportValidity()) {scoreScrollTo('scoreSimForm'); return;}
    $('scoreSimForm').requestSubmit();
};
$('scoreSimForm').onsubmit = event => {
    event.preventDefault();
    scoreSimForget();
    const errors = scorePageErrors();
    if (errors.length) {showSimulation('scoreSimResult', errors.map(e => '• ' + esc(e)).join('<br>'), true); scoreScrollTo('scoreSimPanel'); return;}
    // 试算用当前页面上的评分组（不需要先保存），不写任何数据。指纹在发请求前记下：响应回来时输入或草稿已变，结果立即标为过期。
    // 多次点击时由 runSimulation 保证只认最后一次请求
    sim.replay = false; sim.version = null;
    const input = PAGE.simRequest(), requested = '', key = scoreSimNowKey();
    runSimulation('scoreSimResult', 'scoreSimRun', PAGE.base + '/simulate', {rule: scoreRuleJson(), input}, requested,
        {compact: true, input, render: PAGE.render, after: () => {sim.key = key; scoreSimShown();}});
    scoreScrollTo('scoreSimPanel');
};
$('scoreSimForm').addEventListener('input', scoreSimStaleCheck);
$('scoreSimForm').addEventListener('change', scoreSimStaleCheck);
$('scoreSave').onclick = async () => {
    const button = $('scoreSave');
    button.disabled = true;
    try {
        const who = scoreOperator();
        const errors = scorePageErrors();
        if (errors.length) throw Error(errors.join('；'));
        const view = await api(PAGE.base + '/draft', {method: 'PUT', body: JSON.stringify({
            rule: scoreRuleJson(), operator: who, expectedDraftVersion: score.view && score.view.draft ? score.view.draft.version : null})});
        scoreApplyView(view);
        scoreShowCheck(`<div class="good">草稿已保存（操作人 ${esc(who)}）。草稿不影响实际评分，发布后才生效。</div>`);
    } catch (error) {scoreShowCheck(`<div class="err">${esc(error.message)}</div>`);}
    finally {button.disabled = false;}
};
$('scorePublish').onclick = async () => {
    const button = $('scorePublish');
    button.disabled = true;
    try {
        const who = scoreOperator();
        if (!score.view.published && !score.view.draft) throw Error('没有可发布的草稿');
        if (score.dirty) throw Error('页面上的修改还没有保存成草稿：请先「保存草稿」，再发布');
        const check = await scoreValidate();
        if (!check || !check.ok) return;                          // 有错误：结果已显示，不进入发布
        // 发布确认：有提示项时必须勾选确认；生效时间可留空（= 发布当时）
        $('scoreCheck').insertAdjacentHTML('beforeend', `<div class="notice" id="scoreConfirm">
            <b>确认发布为新版本</b>（操作人 ${esc(who)}）。已发布版本不可修改、不可覆盖。
            <div class="field" style="margin-top:8px"><label for="scoreEffectiveFrom">生效时间（HKT，可留空 = 发布当时生效）</label>
                <input id="scoreEffectiveFrom" type="datetime-local" step="60" title="不得早于当前最新版本的生效时间"></div>
            ${check.warnings.length ? `<label class="gcheck"><input type="checkbox" id="scoreAck"> 我已阅读上面的 ${check.warnings.length} 条提示，并用模拟试算确认过覆盖范围</label>` : ''}
            <div class="actions" style="margin-top:10px"><button type="button" class="btn" id="scoreConfirmYes">确认发布</button><button type="button" class="btn secondary" id="scoreConfirmNo">取消</button></div></div>`);
        $('scoreConfirmNo').onclick = () => $('scoreConfirm').remove();
        $('scoreConfirmYes').onclick = async () => {
            const yes = $('scoreConfirmYes');
            yes.disabled = true;
            try {
                if (check.warnings.length && !$('scoreAck').checked) throw Error('请先勾选确认提示项');
                const at = $('scoreEffectiveFrom').value;
                const result = await api(PAGE.base + '/publish', {method: 'POST', body: JSON.stringify({
                    expectedDraftVersion: score.view.draft ? score.view.draft.version : null, operator: who,
                    effectiveFrom: at || null, acknowledgeCoverageGaps: !!check.warnings.length})});
                scoreApplyView(result.view);
                // 发布前的试算结果（按草稿算的）已不代表现状：清掉并提示重新试算，避免把旧结果当成发布后的评分
                scoreSimForget();
                showSimulation('scoreSimResult', `<div class="notice">评分规则已发布 v${result.published.version}。发布前的试算结果已清除，请重新试算查看发布后的评分。</div>`, false);
                scoreShowCheck(`<div class="good">已发布 v${result.published.version}，生效时间 ${esc(String(result.published.effectiveFrom).replace('T', ' '))}（操作人 ${esc(who)}）。</div>`);
            } catch (error) {
                yes.disabled = false;
                $('scoreCheck').insertAdjacentHTML('afterbegin', `<div class="err">${esc(error.message)}</div>`);
            }
        };
    } catch (error) {scoreShowCheck(`<div class="err">${esc(error.message)}</div>`);}
    finally {button.disabled = false;}
};
// 历史版本回放：用右栏的试算交易 + 指定的已发布版本重新评分。结果仍显示在「速度评分规则」页签的结果区并标明版本；
// 只读取不可变的历史版本，不改变当前生效版本，也不碰页面上的评分草稿（草稿 DOM 原样保留）
$('scoreHistory').addEventListener('click', event => {
    const button = event.target.closest('[data-replay]');
    if (!button) return;
    button.disabled = true;
    const version = button.dataset.replay;
    const input = PAGE.simRequest(), requested = '';
    const complete = $('scoreSimForm').checkValidity();
    sim.replay = true; sim.version = Number(version);
    const key = scoreSimNowKey();
    PAGE.showTab('score');
    if (!complete) {
        showSimulation('scoreSimResult', '<div class="err">试算交易还没填完整：请先在右侧表单补全必填项，再回放。</div>', true);
        scoreScrollTo('scoreSimForm');
        button.disabled = false;
        return;
    }
    runSimulation('scoreSimResult', 'scoreSimRun', `${PAGE.base}/versions/${version}/replay`, input, requested,
        {compact: true, input, render: PAGE.render, after: () => {sim.key = key; scoreSimShown();}}).finally(() => {button.disabled = false;});
});

// ---------- 进入页签 / 初始化 ----------
// 从截单页签回到评分页签：把截单页筋试算交易的取值带过来，方便用同一笔交易对照（输入变了，已有结果随之标记过期）
function c5ScoreTabShown() {
    const map = {scoreSimProvider: 'simProvider', scoreSimCurrency: 'simCurrency', scoreSimCountry: 'simCountry', scoreSimRegion: 'simRegion', scoreSimBic: 'simBic', scoreSimCharge: 'simCharge', scoreSimAt: 'at', scoreSimRequested: 'requested'};
    Object.keys(map).forEach(target => { $(target).value = $(map[target]).value; });   // 下拉框里没有对应选项时浏览器会保持原选项
    scoreSimStaleCheck();
}
// 进入历史版本页签：标明回放会用哪笔试算交易（表单在「速度评分规则」页签）
function c5HistoryTabShown() {
    const value = id => $(id).value.trim() || null;
    $('scoreReplayInput').textContent = `回放使用的试算交易（取自「速度评分规则」页签右侧的表单，在这里改不了）：${value('scoreSimProvider')} · ${value('scoreSimCurrency')} · 国家 ${value('scoreSimCountry') || '—'} · 地区 ${value('scoreSimRegion') || '—'} · BIC ${value('scoreSimBic') || '—'} · ${value('scoreSimCharge')} · 模拟时间 ${value('scoreSimAt') || '当前时间'}（HKT） · 请求起息日 ${value('scoreSimRequested') || '香港当日'}`;
}
async function c5ScoreInit(view, providers, currencies) {
    $('scoreSimProvider').innerHTML = providers.map(p => `<option value="${esc(p.code)}">${esc(p.code)} · ${esc(p.name)}</option>`).join('');
    $('scoreSimProvider').value = ($('simProvider') && $('simProvider').value) || 'PROV-T1';
    // 币种下拉框只有需要交易要素的规则（C5 / C8）才有；C9 等只按合作方评分的页面没有这个字段
    if ($('scoreSimCurrency')) {
        $('scoreSimCurrency').innerHTML = currencies.map(c => `<option value="${esc(c)}">${esc(c)}</option>`).join('');
        $('scoreSimCurrency').value = ($('simCurrency') && $('simCurrency').value) || 'USD';
    }
    score.providers = (providers || []).slice();
    try {score.fields = await api('/field-metadata');} catch (error) {$('scoreGroups').innerHTML = `<div class="err">字段元数据读取失败：${esc(error.message)}</div>`;}
    // 函数目录：函数库里没有可用于本规则的函数时为空，条件编辑器只能加字段条件（函数节点入口会给提示）
    try {score.catalog = await api('/function-metadata/available?ruleCode=' + PAGE.ruleCode);} catch (error) {score.catalog = {functions: [], paths: []};}
    if (!(score.catalog.functions || []).length)
        $('scoreMeta').insertAdjacentHTML('afterend', `<div class="notice warn">函数库里还没有可用于 ${PAGE.ruleCode} 的函数：如需在评分组里使用函数条件，请到函数库把函数的「适用规则」勾选 ${PAGE.ruleCode}。</div>`);
    scoreApplyView(view);
}
