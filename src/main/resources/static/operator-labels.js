'use strict';
/**
 * 比较运算符的统一显示映射（所有规则编辑器共用）。
 *
 * 后端枚举编码（EQ / NE / GT / GTE / LT / LTE …）只用于存储、接口和 AviatorScript 表达式；
 * 页面上的下拉框、「可读条件」「规则预览」「表达式说明」一律显示业务人员可读的中文运算符。
 * 下拉框 option 的 value 仍是枚举编码，保存 / 加载 / 编辑 / 发布 / 历史回放都不经过这里。
 *
 *   operatorLabel('GTE')   → '大于等于 ≥'   下拉选项、可读条件
 *   operatorSymbol('GTE')  → '≥'           紧凑的规则预览
 *   operatorOptions(['EQ','LT'])  → [{value:'EQ',label:'等于 ='}, …]
 *
 * 未登记的运算符原样返回编码，不会因为新增枚举而显示成空。
 * 显示文本里含 < > ≠ ≥ ≤，放进 HTML 时必须经过页面全局的 esc()。
 */
const OPERATOR_LABELS = Object.freeze({
    EQ: '等于 =',
    NE: '不等于 ≠',
    GT: '大于 >',
    GTE: '大于等于 ≥',
    LT: '小于 <',
    LTE: '小于等于 ≤',
    IN: '属于 IN',
    NOT_IN: '不属于 NOT_IN',
    CONTAINS: '包含 CONTAINS',
    NOT_CONTAINS: '不包含 NOT_CONTAINS'
});
const OPERATOR_SYMBOLS = Object.freeze({EQ: '=', NE: '≠', GT: '>', GTE: '≥', LT: '<', LTE: '≤'});
// 运算符编码 → 中文描述（没有登记的编码原样返回）
function operatorLabel(code) {
    return Object.prototype.hasOwnProperty.call(OPERATOR_LABELS, code) ? OPERATOR_LABELS[code] : String(code ?? '');
}
// 运算符编码 → 符号；没有符号的运算符（IN、CONTAINS 等）退回中文描述
function operatorSymbol(code) {
    return Object.prototype.hasOwnProperty.call(OPERATOR_SYMBOLS, code) ? OPERATOR_SYMBOLS[code] : operatorLabel(code);
}
// 下拉框选项：value 保持枚举编码，label 为中文描述；只保留列表里出现的运算符，顺序不变
function operatorOptions(codes) {
    return (Array.isArray(codes) ? codes : []).map(code => ({value: code, label: operatorLabel(code)}));
}
// 渲染 <select> 里的运算符选项；selected 为当前选中的枚举编码。依赖页面全局的 esc
// 各页面的 HTML 转义函数名字不同（esc / c2Esc），按页面上可用的那个来
function operatorOptionHtml(codes, selected) {
    const escapeHtml = typeof esc === 'function' ? esc : (typeof c2Esc === 'function' ? c2Esc : null);
    if (!escapeHtml) throw new Error('operatorOptionHtml 需要页面提供 esc 或 c2Esc');
    return operatorOptions(codes).map(op => `<option value="${escapeHtml(op.value)}" ${op.value === selected ? 'selected' : ''}>${escapeHtml(op.label)}</option>`).join('');
}
