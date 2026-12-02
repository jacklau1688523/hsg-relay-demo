(function () {
    const host = document.querySelector('[data-check-switch]');
    if (!host) return;
    const code = host.dataset.checkSwitch;
    // 打分项（C5 / C7 / C8 / C9）的开关只控制是否评分，不过滤候选
    const scoring = ['C5', 'C7', 'C8', 'C9'].includes(code);
    const name = {C5: 'C5 速度', C7: 'C7 成本', C8: 'C8 偏好', C9: 'C9 履约'}[code];
    host.innerHTML = `<div style="display:flex;align-items:center;gap:12px;flex-wrap:wrap">
        <label style="display:flex;align-items:center;gap:9px;font-weight:700;cursor:pointer">
            <input id="stageCheckEnabled" type="checkbox" checked style="width:auto">启用 ${scoring ? '评分' : `${code} 校验`}
        </label><span id="stageCheckStatus" class="muted">正在读取配置…</span>
    </div><div class="muted" style="margin-top:6px">${scoring
        ? (code === 'C7' ? '关闭后，单合作方试算与综合路由均不计算成本和 C7 得分；综合评分按其余评分项的权重折算，预估成本不作为排序依据。其他评分 / 校验项保持各自设置。'
        : `关闭后，综合路由不计算 ${name}得分；综合评分按其余评分项的权重折算（得分×权重之和 ÷ 权重之和），该项不过滤候选、0 分也不剔除。其他评分 / 校验项保持各自设置。`)
        : `关闭后，独立模拟与综合路由均跳过 ${code} 过滤；其他校验项保持各自设置。`}</div>`;
    const checkbox = host.querySelector('#stageCheckEnabled');
    const status = host.querySelector('#stageCheckStatus');
    const url = '/api/check-switches/' + code;
    checkbox.disabled = true;
    fetch(url).then(async response => {
        if (!response.ok) throw new Error('读取校验开关失败');
        return response.json();
    }).then(state => {
        checkbox.checked = state.enabled;
        status.textContent = state.enabled ? '当前开启' : '当前关闭';
        checkbox.disabled = false;
    }).catch(error => { status.textContent = error.message; });
    checkbox.addEventListener('change', async () => {
        const desired = checkbox.checked;
        checkbox.disabled = true;
        status.textContent = '保存中…';
        try {
            const response = await fetch(url, {
                method: 'PUT', headers: {'Content-Type': 'application/json'},
                body: JSON.stringify({enabled: desired})
            });
            if (!response.ok) throw new Error('保存校验开关失败');
            const saved = await response.json();
            checkbox.checked = saved.enabled;
            status.textContent = saved.enabled ? (scoring ? '已开启，综合路由将计算得分' : '已开启，模拟与路由将执行校验')
                : (scoring ? '已关闭，综合路由不计算得分' : '已关闭，模拟与路由将跳过校验');
        } catch (error) {
            checkbox.checked = !desired;
            status.textContent = error.message;
        } finally { checkbox.disabled = false; }
    });
})();
