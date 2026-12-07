'use strict';
const el = id => document.getElementById(id), esc = x => String(x ?? '—').replace(/[&<>"']/g, c => ({
    '&': '&amp;',
    '<': '&lt;',
    '>': '&gt;',
    '"': '&quot;',
    "'": '&#39;'
}[c]));
let revision;
// 「合作方」下拉里表示「全部合作方」的取值：选它时不限定合作方（上送空的 includeProviders，按正式口径只看 LIVE 合作方）
const ALL_PROVIDERS = 'ALL';
const params = new URLSearchParams(location.search);
const fieldDefs = [
    // 下拉：ALL + 全部合作方（含未上线的）。默认 ALL；地址栏 ?includeProvider=编码 可预选一个合作方
    ['includeProviders', '合作方', params.get('includeProvider') || ALL_PROVIDERS, 'provider'],
    // 交易编号由系统按时间戳生成（见 newPaymentId）：进入页面和每次执行 Check 时都换新的，输入框只读
    ['paymentId', '交易编号', '', 'payment-id'],
    ['clientId', '客户', 'C10002', 'client'],
    // 国籍是多值（董事、UBO 各自的国籍清单）：多选下拉，选项与 C2 页受益行国家同一份 ISO 清单
    ['directorUboNationalities', '董事/UBO国籍', 'CN', 'country-multi'],
    ['debitCurrency', '扣账币种', 'USD', 'currency'],
    ['paymentCurrency', '交易币种', 'USD', 'currency'],
    ['amount', '交易金额', '10000', 'number'],
    ['chargeOption', '扣费方式', 'SHA', ['OUR', 'SHA', 'BEN']],
    // 国家的单选下拉：选项与「董事/UBO国籍」同一份 ISO 清单；受益银行国家、受益人国家默认 US，客户国家默认 HK
    ['beneficiaryBankCountry', '受益银行国家', 'US', 'country'],
    ['beneficiaryAddressCountry', '受益人国家', 'US', 'country'],
    ['beneficiaryBankBic', '受益行 BIC', 'CHASUS33'],
    ['beneficiaryRegion', '受益地区', ''],
    ['clientCountry', '客户国家', 'HK', 'country'],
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
        // 合作方清单取不到时表单照常可用：「合作方」下拉暂时只有 ALL，并提示原因
        const [clients, v, c2Options, providerList] = await Promise.all([api('/clients'), loadConfig(), api('/c2/regulatory-rules/options'),
            api('/providers').then(list => ({list}), e => ({list: [], error: e.message}))]);
        const currencies = Object.keys(v.config.hkdRates);
        const countries = (c2Options.countries || []).filter(x => x.code !== 'ALL');
        // 上次在这个浏览器里填过的内容带得回来就直接带出，不用重填（见 formValue）；交易编号不记，每次都是新的
        const saved = loadSavedForm();
        el('fields').innerHTML = fieldDefs.map(([id, label, value, type]) => {
            if (type === 'country-multi') return multiSelectHtml(id, label, countries, formValue(saved, id, value, x => Array.isArray(x) && x.every(c => countries.some(o => o.code === c))));
            // 国家的单选下拉：记住的取值已不在 ISO 清单里（例如以前在文本框里手输的写法）时回到默认值
            if (type === 'country') return countrySelectHtml(id, label, countries, formValue(saved, id, value, x => countries.some(c => c.code === x)));
            // 地址栏指定的合作方优先于上次记住的；记住的编码已不存在时 providerSelectHtml 回到 ALL
            if (type === 'provider') return providerSelectHtml(id, label, providerList.list, params.get('includeProvider') || formValue(saved, id, value, x => typeof x === 'string'));
            if (type === 'payment-id') return paymentIdHtml(id, label);
            let options = Array.isArray(type) ? type : type === 'currency' ? currencies : type === 'client' ? clients.map(c => c.clientId) : null;
            // 下拉：记住的取值不在当前选项里（币种、客户等变了）时回到默认值；文本类输入框按类型校验格式（没有专门校验的类型按文本处理）
            value = options ? formValue(saved, id, value, x => options.includes(x)) : formValue(saved, id, value, inputValid[type || 'text'] || inputValid.text);
            return `<label>${esc(label)}${options ? `<select id="${id}">${options.map(o => `<option ${o === value ? 'selected' : ''}>${esc(o)}</option>`).join('')}</select>` : `<input id="${id}" value="${esc(value)}" type="${type || 'text'}" ${type === 'number' ? 'min="0.000001" step="any"' : ''}>`}</label>`;
        }).join('');
        initMultiSelect('directorUboNationalities');
        if (providerList.error) el('error').textContent = `合作方清单加载失败：${providerList.error}（「合作方」暂时只有 ALL）`;
    } catch (e) {
        el('error').textContent = e.message;
    }
}

/**
 * 「合作方」下拉：首项 ALL（全部合作方），其后是全部合作方（含未上线的），显示「编码 · 名称」，按编码排序。
 * 默认选中 ALL；地址栏预选的编码只有在清单里、且只指定了一个时才生效。
 */
function providerSelectHtml(id, label, providers, value) {
    const wanted = String(value || '').split(',').map(x => x.trim()).filter(Boolean);
    const selected = wanted.length === 1 && providers.some(p => p.code === wanted[0]) ? wanted[0] : ALL_PROVIDERS;
    const options = [{code: ALL_PROVIDERS, name: '全部合作方'}, ...providers.slice().sort((a, b) => a.code.localeCompare(b.code))];
    return `<label>${esc(label)}<select id="${id}">${options.map(o => `<option value="${esc(o.code)}" ${o.code === selected ? 'selected' : ''}>${esc(o.code)} · ${esc(o.name)}</option>`).join('')}</select></label>`;
}

/**
 * 国家下拉：ISO 3166-1 清单（与「董事/UBO 国籍」多选同一份，显示「代码 · 中文名」；没有 ALL——交易要素是一个具体的国家）。
 * 取值不在清单里时（清单为空，或默认值不在其中）仍把它保留为选项，下拉不会没有可选项。
 * 表单是两列布局，下拉收起时放不下的长名称会被浏览器截断（例如默认的「HK · 中国香港特别行政区」），所以带上 title：悬停能看到完整的名称，改选后同步更新（见下方 change 监听）。
 */
function countrySelectHtml(id, label, countries, value) {
    const list = countries.some(c => c.code === value) ? countries : [...countries, {code: value, name: ''}];
    const text = o => o.name ? `${o.code} · ${o.name}` : o.code;
    return `<label>${esc(label)}<select id="${id}" data-country title="${esc(text(list.find(o => o.code === value)))}">${list.map(o => `<option value="${esc(o.code)}"${o.code === value ? ' selected' : ''}>${esc(text(o))}</option>`).join('')}</select></label>`;
}

// 交易编号：香港时间的时间戳（yyyyMMddHHmmss，14 位数字）。进入页面和每次执行 Check 都生成新的；与上一笔落在同一秒时顺延到下一秒，
// 所以同一浏览器里每次 Check 的编号都不重复。上一笔的时间记在 localStorage、每次生成时重新读取：刷新页面或另开标签页也不会重复
const PAYMENT_ID_KEY = 'routing.paymentId.at';
const hongKongTime = new Intl.DateTimeFormat('en-CA', {timeZone: 'Asia/Hong_Kong', year: 'numeric', month: '2-digit', day: '2-digit',
    hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23'});
const stamp = at => {
    const parts = Object.fromEntries(hongKongTime.formatToParts(new Date(at)).map(p => [p.type, p.value]));
    return `${parts.year}${parts.month}${parts.day}${parts.hour}${parts.minute}${parts.second}`;
};
// 本页面上一次发出的时间；本地存储不可用时只在本次页面内去重
let lastPaymentIdAt = 0;

function newPaymentId() {
    const now = Date.now();
    let last = lastPaymentIdAt;
    try {
        last = Math.max(last, Number(localStorage.getItem(PAYMENT_ID_KEY)) || 0);
    } catch (e) {
        // 浏览器禁用了本地存储
    }
    // 现在还没走出上一笔所在的那一秒：用下一秒的时间戳，保证比上一笔新
    lastPaymentIdAt = Math.floor(now / 1000) > Math.floor(last / 1000) ? now : (Math.floor(last / 1000) + 1) * 1000;
    try {
        localStorage.setItem(PAYMENT_ID_KEY, String(lastPaymentIdAt));
    } catch (e) {
        // 同上
    }
    return stamp(lastPaymentIdAt);
}

/** 交易编号输入框：只读，值是生成时刻的时间戳；悬停提示说明来源。 */
function paymentIdHtml(id, label) {
    return `<label>${esc(label)}<input id="${id}" value="${newPaymentId()}" type="text" readonly title="系统按时间戳生成（香港时间 yyyyMMddHHmmss），进入页面和每次执行 Check 时自动更新"></label>`;
}

/** 多选下拉：收起时同普通输入框、显示已选值，展开后是带复选框的选项列表，可按代码或名称筛选；取值见 multiValues。 */
function multiSelectHtml(id, label, items, value) {
    // value：逗号分隔的字符串，或已选代码的数组（带出上次记住的取值时）
    const selected = Array.isArray(value) ? value.map(String) : String(value || '').split(',').map(x => x.trim()).filter(Boolean);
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

// ---- 表单记忆：同一浏览器里记住上次在「交易信息」里填的内容，下次进入页面直接带出，不用重填。交易编号不记（每次都是新的） ----
const FORM_KEY = 'routing.form.v1';
// 文本类输入框（按 type）记住的取值要过的格式校验，只用来挡住过期 / 损坏的存储内容：输入框自己接受的写法（数字的科学计数法、清空后的空值）都算有效；
// 下拉、多选的取值须在当前选项里（见 init）
const inputValid = {
    text: v => typeof v === 'string',
    number: v => typeof v === 'string' && (v === '' || (/^[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?$/.test(v) && Number.isFinite(Number(v)))),
    date: v => typeof v === 'string' && (v === '' || /^\d{4}-\d{2}-\d{2}$/.test(v)),
    'datetime-local': v => typeof v === 'string' && (v === '' || /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d{1,3})?)?$/.test(v))
};

/** 上次记住的表单数据（字段 → 取值）；没有、或内容不是对象时返回 null。 */
function loadSavedForm() {
    try {
        const saved = JSON.parse(localStorage.getItem(FORM_KEY) || 'null');
        return saved && typeof saved === 'object' && !Array.isArray(saved) ? saved : null;
    } catch (e) {
        // 内容不是合法 JSON，或浏览器禁用了本地存储
        return null;
    }
}

/** 字段进入页面时的取值：上次记住的取值通过校验就用它，否则用默认值。 */
function formValue(saved, id, fallback, valid) {
    const v = saved ? saved[id] : undefined;
    return v !== undefined && valid(v) ? v : fallback;
}

/** 把表单当前的取值记到浏览器里（交易编号除外）。字段一变就记，执行 Check 时再记一次（浏览器自动填充不一定触发 input 事件）。 */
function saveForm() {
    const data = {};
    for (const [id] of fieldDefs) {
        if (id !== 'paymentId') data[id] = id === 'directorUboNationalities' ? multiValues(id) : el(id).value;
    }
    try {
        localStorage.setItem(FORM_KEY, JSON.stringify(data));
    } catch (e) {
        // 浏览器禁用了本地存储：下次进入页面按默认值展示
    }
}

el('fields').addEventListener('input', saveForm);
el('fields').addEventListener('change', saveForm);
// 国家下拉收起时长名称会被截断：悬停提示（title）显示完整的「代码 · 中文名」，改选后跟着变
el('fields').addEventListener('change', e => {
    const option = e.target.matches?.('select[data-country]') ? e.target.selectedOptions[0] : null;
    if (option) e.target.title = option.textContent;
});

el('routeForm').addEventListener('submit', async e => {
    e.preventDefault();
    el('error').textContent = '';
    el('run').disabled = true;
    try {
        // 交易编号：每次执行 Check 都换成新的时间戳（同一秒内连续执行时顺延），保证每次 Check 的交易编号唯一
        el('paymentId').value = newPaymentId();
        // 这次用的交易要素记下来，下次进入页面直接带出
        saveForm();
        let req = {};
        for (const [id] of fieldDefs) req[id] = el(id).value || null;
        req.amount = Number(req.amount);
        // 合作方：ALL 不限定（上送空清单）；选了具体合作方时只校验它，其他合作方忽略
        req.includeProviders = el('includeProviders').value === ALL_PROVIDERS ? [] : [el('includeProviders').value];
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
    const rows = [fieldDefs.map(([, label]) => label), fieldDefs.map(([id, , value]) => id === 'paymentId' ? newPaymentId() : value)];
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
