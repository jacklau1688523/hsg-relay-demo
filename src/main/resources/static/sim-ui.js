// 各校验页（C1–C9）「模拟 / 试算 / 回放」入口的显示开关：读取 /api/ui/simulation（来源 application.yml 的 hsg.simulation）。
// 关闭的页面：带 data-sim="<编码>" 的元素整体隐藏；若它是一侧栏，所在的网格收成单列；父容器的子元素全部隐藏时父容器也隐藏。
// 只影响页面展示，/simulate 等接口不受影响。请在 <head> 里尽早引入，避免关闭时模拟区域先闪一下。
(function () {
    const root = document.documentElement;
    const style = document.createElement('style');
    // 样式由脚本注入（C1 页没有引入 hsg-style.css）：收成单列 / 整体隐藏两个辅助类也在这里定义
    const HELPERS = '.sim-collapse{grid-template-columns:minmax(0,1fr)!important}.sim-gone{display:none!important}';
    style.textContent = 'html.sim-pending [data-sim]{visibility:hidden!important}' + HELPERS;
    document.head.appendChild(style);
    root.classList.add('sim-pending');
    const finish = () => root.classList.remove('sim-pending');
    fetch('/api/ui/simulation').then(response => {
        if (!response.ok) throw new Error('读取模拟入口配置失败');
        return response.json();
    }).then(state => {
        const off = Object.keys(state.shown || {}).filter(code => state.shown[code] === false);
        if (!off.length) { style.textContent = HELPERS; finish(); return; }
        const selector = off.map(code => `[data-sim~="${code}"]`).join(',');
        style.textContent = selector + '{display:none!important}' + HELPERS;
        root.classList.add('sim-off');
        off.forEach(code => root.classList.add('sim-off-' + code.toLowerCase()));
        const hidden = element => element.matches(selector);
        document.querySelectorAll(selector).forEach(element => {
            const parent = element.parentElement;
            if (!parent) return;
            if (getComputedStyle(parent).display === 'grid' && parent.querySelector(':scope > ' + selector)) parent.classList.add('sim-collapse');
            // 父容器的子元素全部隐藏且它本身是多列布局（网格 / 弹性）时整体隐藏；普通容器（如标题）保留，避免连标题一起藏掉
            const layout = getComputedStyle(parent).display;
            if ((layout === 'grid' || layout === 'flex') && [...parent.children].every(hidden)) parent.classList.add('sim-gone');
        });
        finish();
    }).catch(() => { style.textContent = ''; finish(); });
})();
