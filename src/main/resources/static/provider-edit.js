'use strict';
// 合作方新增 / 编辑：/provider-edit.html 为新增，/provider-edit.html?code=合作方编码 为编辑。
// 列表在 /providers.html，准入、MTD、客户排除、审批和合作方限制在 /provider-detail.html 维护；共用接口与字典在 provider-common.js。
const state = {tags: [], code: null, version: null, checks: [], balanceCurrencies: []};
const params = new URLSearchParams(location.search);
const code = params.get('code');
// 改编码确认框里逐项列出将被一并同步的配置：接口字段 · 名称 · 量词（字段与 /rename-impact 返回一致）
const RENAME_LABELS = [
    ['capabilities', '能力标签', '项'],
    ['appetites', 'C1 准入', '行'],
    ['restrictions', 'C2 合作方限制', '行'],
    ['usages', 'MTD 模拟数据', '行'],
    ['clientExclusions', '客户排除', '行'],
    ['caseApprovals', '个案审批', '行'],
    ['reaches', 'C3 业务覆盖', '行'],
    ['balances', 'C4 往来账余额', '行'],
    ['snapshots', '往来账余额快照', '行'],
    ['snapshotHistory', '往来账余额历史', '行'],
    ['syncLogs', '往来账同步日志', '条'],
    ['reservations', '往来账资金占用', '行'],
    ['syncConfig', '往来账同步配置', '项'],
    ['fees', 'C7 手续费', '行'],
    ['fxWindows', '外汇窗口', '行'],
    ['preferences', 'C8 偏好规则', '行'],
    ['agreements', 'C9 履约协议', '行'],
    ['usageCounters', '当日 / 当月累计', '项'],
    ['scoreRules', '评分规则（草稿 / 已发布版本）', '份'],
    ['c6Rules', 'C6 限额规则（草稿 / 已发布版本）', '份'],
    ['conditions', '条件树（全局条件 / 准入 / 监管规则）', '份']
];

// 新增时尚无接口返回的 checks：六项都按未通过展示，其中头寸资金 / nostro 账号 / BIC 随表单实时重算
function baseChecks() {
    const labels = ['业务覆盖', '手续费', '业务准入', '头寸资金', 'nostro 账号', 'SWIFT BIC'];
    const details = ['至少一条启用覆盖行', '至少一条手续费配置', '至少一条当前生效准入行', '资金校验开启时至少一条往来账余额行', '状态为 LIVE 时必填', 'SWIFT 通道需8或11位 BIC'];
    return ['reach', 'fee', 'appetite', 'funding', 'nostro', 'bic'].map((key, i) => ({key, label: labels[i], passed: false, detail: details[i]}));
}

// 上线准备检查：编辑时以接口返回的 checks 为底，按表单当前值重算头寸资金 / nostro 账号 / BIC；同时同步必填项和准入复核提示。
// 头寸资金看的是「往来账余额与占用」里这家合作方已保存的余额行（不在本表单维护，进入页面时取一次）：资金校验开关开启时至少一条，关闭时 C4 跳过、不要求
function readiness() {
    const checks = state.checks.map(c => ({...c}));
    for (const c of checks) {
        if (c.key === 'funding') c.passed = $('fundingCheckEnabled').value !== 'true' || state.balanceCurrencies.length > 0;
        if (c.key === 'nostro') c.passed = !!$('nostroAccount').value.trim();
        if (c.key === 'bic') c.passed = $('channel').value !== 'SWIFT' || /^[A-Z]{6}[A-Z0-9]{2}([A-Z0-9]{3})?$/.test($('bic').value.trim());
    }
    renderReadiness(checks);
    $('bic').required = $('channel').value === 'SWIFT';
    $('nostroAccount').required = $('status').value === 'LIVE';
    $('reviewInfo').textContent = reviewText($('appetiteReviewDate').value, $('relationshipOwner').value);
}

// 把接口返回的 View 填入表单；传空时是空白的新增表单
function fill(v = null) {
    const p = v?.provider || {code: '', name: '', providerType: 'OTHER_BANK', status: 'NOT_LIVE', channel: 'SWIFT', fundingCheckEnabled: true, priority: 99};
    state.code = v ? p.code : null;
    state.version = v ? p.version : null;
    state.checks = v ? v.checks : baseChecks();
    for (const key of ['code', 'name', 'status', 'channel', 'bic', 'nostroAccount', 'relationshipOwner', 'appetiteReviewDate']) $(key).value = p[key] ?? '';
    $('providerType').value = type(p);
    $('priority').value = Math.min(99, Math.max(1, p.priority || 99));
    $('fundingCheckEnabled').value = String(p.fundingCheckEnabled);
    $('tags').innerHTML = state.tags.map(t => `<label class="tagcheck"><input name="tag" type="checkbox" value="${esc(t.tagCode)}" ${v?.capabilityTags.includes(t.tagCode) ? 'checked' : ''}>${esc(t.tagCode)} · ${esc(t.tagName)}</label>`).join('');
    $('formTitle').textContent = v ? '编辑合作方' : '新增合作方';
    $('version').textContent = v ? `合作方编码 ${p.code} · 数据版本 ${p.version}` : '编码保存后可在本页修改，关联配置随之同步';
    $('renameHint').style.display = v ? '' : 'none';
    document.title = v ? `HSG RELAY | 编辑合作方 · ${p.code}` : 'HSG RELAY | 新增合作方';
    $('detailLink').style.display = v ? '' : 'none';
    if (v) {
        $('detailLink').href = `/provider-detail.html?code=${encodeURIComponent(p.code)}`;
    }
    $('formError').textContent = '';
    $('formGood').textContent = '';
    const legacy = v && (p.priority > 99 || p.providerType === 'PAYMENT_NETWORK');
    $('legacyHint').style.display = legacy ? 'block' : 'none';
    $('legacyHint').textContent = '旧演示数据的支付网络类型和超范围优先级已在表单中按文档规范显示；保存后更新为 NETWORK / 1–99。';
    readiness();
}

// ---- 页面 ----
async function show() {
    const editing = !!code;
    $('formTitle').textContent = editing ? '编辑合作方' : '新增合作方';
    $('version').textContent = editing ? `合作方编码 ${code}` : '编码保存后可在本页修改，关联配置随之同步';
    document.title = editing ? `HSG RELAY | 编辑合作方 · ${code}` : 'HSG RELAY | 新增合作方';
    $('pageError').textContent = '';
    $('loading').hidden = false;
    try {
        const [tags, view, balances] = await Promise.all([
            api('/c2/capability-tags'),
            code ? api(`/provider-management/${encodeURIComponent(code)}`) : null,
            code ? api('/c4/balances') : null
        ]);
        state.tags = tags;
        // 「往来账余额与占用」里这家合作方已保存的余额行（新增时尚不存在合作方，自然没有）
        state.balanceCurrencies = (balances?.rows || []).map(r => r.balance).filter(b => b.provider === code).map(b => b.currency);
        $('providerType').innerHTML = options(types, 'OTHER_BANK');
        $('loading').hidden = true;
        $('editor').classList.remove('hidden');
        fill(view);
    } catch (e) {
        $('loading').hidden = true;
        $('editor').classList.add('hidden');
        $('pageError').textContent = e.message;
    }
}

// 改编码前先读取同步影响，把将被一并改成新编码的配置逐项写进确认框（与删除的确认框同一做法）；取消则不保存
async function confirmRename(from, to) {
    const impact = await api(`/provider-management/${encodeURIComponent(from)}/rename-impact?to=${encodeURIComponent(to)}`);
    const synced = RENAME_LABELS.filter(([key]) => impact[key] > 0).map(([key, label, unit]) => `${label} ${impact[key]} ${unit}`);
    const cascade = synced.length ? `\n\n将一并改成新编码：${synced.join('、')}。` : '\n\n这家合作方目前没有需要同步的关联配置。';
    if (!confirm(`确定把合作方编码 ${from} 改为 ${to}？保存后立即生效。${cascade}\n\n审计和路由决策历史保留原编码。`))
        throw new Error(`已取消：合作方编码仍为 ${from}，本次未保存。`);
}

for (const key of ['nostroAccount', 'channel', 'status', 'bic', 'relationshipOwner', 'appetiteReviewDate', 'fundingCheckEnabled']) $(key).addEventListener('input', readiness);

$('providerForm').onsubmit = async e => {
    e.preventDefault();
    $('save').disabled = true;
    $('formError').textContent = '';
    $('formGood').textContent = '';
    try {
        const inData = {};
        for (const key of ['code', 'name', 'providerType', 'status', 'channel', 'bic', 'nostroAccount', 'relationshipOwner', 'appetiteReviewDate']) inData[key] = $(key).value.trim() || null;
        inData.priority = Number($('priority').value);
        inData.fundingCheckEnabled = $('fundingCheckEnabled').value === 'true';
        inData.capabilityTags = [...document.querySelectorAll('[name="tag"]:checked')].map(c => c.value);
        inData.version = state.version;
        const creating = !state.code, previousCode = state.code;
        // 编辑时改了编码：先让用户看清会同步哪些配置；请求仍提交到旧编码的地址，由服务端在一个事务里迁移引用
        const renaming = !creating && inData.code !== previousCode;
        if (renaming) await confirmRename(previousCode, inData.code);
        const saved = await api(creating ? '/provider-management' : `/provider-management/${encodeURIComponent(previousCode)}`, {method: creating ? 'POST' : 'PUT', body: JSON.stringify(inData)});
        markChanged();
        // 新增成功后地址栏换成编辑地址：刷新、后退再进来都是编辑这家合作方；改编码后同理换成新编码的地址
        if (creating || renaming) history.replaceState(null, '', `/provider-edit.html?code=${encodeURIComponent(saved.provider.code)}`);
        fill(saved);
        $('formGood').textContent = renaming
            ? `合作方编码已由 ${previousCode} 改为 ${saved.provider.code}（版本 ${saved.provider.version}），引用它的配置已同步到新编码；其它页面请按新编码查看。`
            : `已保存 ${saved.provider.code}，版本 ${saved.provider.version}。状态、资金开关、通道及优先级在下次路由试算生效。`;
    } catch (e) {
        $('formError').textContent = e.message;
    } finally {
        $('save').disabled = false;
    }
};

show();
