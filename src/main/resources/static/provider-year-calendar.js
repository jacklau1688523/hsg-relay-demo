// 合作方详情「截单与工作日日历」的全年日历批量选择。
// 只是「指定年份」节假日的批量编辑视图，不新增节假日类型：编辑的是当前覆盖行 scheduleDraft.dates 里所选年份的日期，
// 与单月日历（provider-detail.js 的 scheduleCalendarMarkup）共用同一份数据。
// 保存走 PUT /c5/schedules/{index}/year：服务端只替换这一年的指定日期，其它年份和每年重复规则不动，整体一个事务。
// scheduleYear = {index（null = 新增尚未保存的覆盖行）, reach, year, edits: 各年份的勾选 Map<year, Set>, base: 各年份打开时的勾选, busy}
let scheduleYear = null;
const scheduleYearDates = year => new Set([...scheduleDraft.dates].filter(day=>day.startsWith(`${year}-`)));
const scheduleYearWeekend = date => [0,6].includes(new Date(Date.UTC(Number(date.slice(0,4)),Number(date.slice(5,7))-1,Number(date.slice(8,10)))).getUTCDay());
const scheduleYearSorted = set => JSON.stringify([...set].sort());
function scheduleYearCurrent(year){const y=scheduleYear;if(!y.edits.has(year))y.edits.set(year,scheduleYearDates(year));return y.edits.get(year);}
function scheduleYearDirtyYears(){const y=scheduleYear;return [...y.edits.keys()].filter(year=>scheduleYearSorted(y.edits.get(year))!==scheduleYearSorted(y.base.get(year)||new Set()));}
// 日期的状态：指定日期（蓝）/ 每年重复（橙）/ 两者都是 / 周末（灰）/ 普通工作日（白）
function scheduleYearKind(date,selected){
    const once=selected.has(date),annual=scheduleDraft.annual.has(date.slice(5)),weekend=scheduleYearWeekend(date);
    const kind=once&&annual?'holiday-both':once?'holiday-once':annual?'holiday-annual':weekend?'weekend':'';
    const status=once?'仅此年节假日'+(annual?' + 每年重复节假日':''):annual?'每年重复节假日':weekend?'周末（默认不工作）':'工作日';
    return {kind,status,once};
}
function scheduleYearMonthMarkup(year,month){
    const selected=scheduleYearCurrent(year),leading=new Date(Date.UTC(year,month-1,1)).getUTCDay(),count=new Date(Date.UTC(year,month,0)).getUTCDate();
    const cells=Array.from({length:leading},()=>'<span></span>');
    for(let day=1;day<=count;day++){
        const date=`${year}-${schedulePad(month)}-${schedulePad(day)}`,{kind,status,once}=scheduleYearKind(date,selected);
        cells.push(`<button type="button" class="${kind}" data-year-day="${date}" aria-label="${date} ${status}${once?'，点击取消':'，点击选中'}" aria-pressed="${once}" title="${date} · ${status}">${day}</button>`);
    }
    const monthDays=[...selected].filter(day=>day.startsWith(`${year}-${schedulePad(month)}-`)).length;
    return `<section class="schedule-year-month" aria-label="${year} 年 ${month} 月"><h3>${month} 月 <span class="muted">已选 ${monthDays} 天</span><span class="schedule-year-tools"><button type="button" class="btn secondary tiny" data-year-workdays="${month}" title="把本月周一到周五都加为指定日期（周末不动）">全选工作日</button><button type="button" class="btn secondary tiny" data-year-clear="${month}" title="取消本月全部指定日期（每年重复不受影响）">清空本月</button></span></h3><div class="schedule-year-grid">${['日','一','二','三','四','五','六'].map(x=>`<span class="weekday">${x}</span>`).join('')}${cells.join('')}</div></section>`;
}
function scheduleYearCounts(){
    const count=`已选择 ${scheduleYearCurrent(scheduleYear.year).size} 天`;
    $('scheduleYearCount').textContent=count;$('scheduleYearFootCount').textContent=count;
    $('scheduleYearClear').disabled=scheduleYear.busy||scheduleYearCurrent(scheduleYear.year).size===0;
}
function scheduleYearRender(){
    const y=scheduleYear;if(!y)return;
    const isNew=y.index===null;
    $('scheduleYearTitle').textContent=`合作方：${code}　·　覆盖行：${isNew?'新增（尚未保存）':'#'+(y.index+1)}　·　币种：${y.reach.currency}　·　国家：${y.reach.country}　·　地区：${y.reach.region}`;
    $('scheduleYearNav').innerHTML=`<button type="button" class="btn secondary tiny" data-year-step="-1" aria-label="上一年"${y.busy?' disabled':''}>‹ 上一年</button><b>${y.year} 年</b><button type="button" class="btn secondary tiny" data-year-step="1" aria-label="下一年"${y.busy?' disabled':''}>下一年 ›</button>`;
    $('scheduleYearBody').innerHTML=Array.from({length:12},(_,i)=>scheduleYearMonthMarkup(y.year,i+1)).join('');
    $('scheduleYearBody').setAttribute('aria-label',`${y.year} 年 12 个月日历`);
    $('scheduleYearSave').disabled=y.busy;$('scheduleYearCancel').disabled=y.busy;
    scheduleYearCounts();
}
function openScheduleYear(){
    if(!scheduleDraft||scheduleYear||$('scheduleYearModal'))return;
    document.body.insertAdjacentHTML('beforeend',`<div class="schedule-year-backdrop" id="scheduleYearModal" role="dialog" aria-modal="true" aria-labelledby="scheduleYearHeading"><div class="schedule-year-dialog"><header class="schedule-year-head"><h2 id="scheduleYearHeading">全年节假日日历</h2><div id="scheduleYearTitle" class="muted"></div><div class="schedule-year-navbar"><div id="scheduleYearNav"></div><span id="scheduleYearCount" class="schedule-year-count"></span></div><div class="schedule-year-legend"><span><i class="holiday-once"></i>仅此年节假日</span><span><i class="holiday-annual"></i>每年重复</span><span><i class="weekend"></i>周末（默认不工作）</span><span><i></i>工作日</span><span class="muted">点击日期选中或取消；只改所选年份的指定日期，不动每年重复规则</span></div></header><div class="schedule-year-body" id="scheduleYearBody" tabindex="-1"></div><div id="scheduleYearError" class="err" role="alert"></div><footer class="schedule-year-foot"><span id="scheduleYearFootCount"></span><button type="button" class="btn secondary" id="scheduleYearClear">清空本年选择</button><span class="schedule-year-footgap"></span><button type="button" class="btn secondary" id="scheduleYearCancel">取消</button><button type="button" class="btn" id="scheduleYearSave">保存本年配置</button></footer></div></div>`);
    const year=Number(hkDateTime().slice(0,4));
    scheduleYear={index:$('scheduleFormPanel').dataset.index===''?null:Number($('scheduleFormPanel').dataset.index),reach:scheduleDraft.reach,year,edits:new Map(),base:new Map(),busy:false};
    scheduleYear.base.set(year,scheduleYearDates(year));
    scheduleYearRender();
    $('scheduleYearModal').classList.add('show');
    $('scheduleYearBody').focus();
}
// 关闭弹窗：有未保存的年份先确认。关闭后单月日历回到「仅此年日期」方式并重绘（它显示的就是同一份数据）
function scheduleYearClose(force){
    const y=scheduleYear;if(!y||y.busy)return false;
    const dirty=scheduleYearDirtyYears();
    if(!force&&dirty.length&&!confirm(`有 ${dirty.length} 个年份的勾选尚未保存（${dirty.join('、')}），关闭后将丢失。确定关闭吗？`))return false;
    $('scheduleYearModal').remove();
    scheduleYear=null;
    if(scheduleDraft){
        scheduleDraft.mode='once';
        const once=document.querySelector('#providerScheduleForm [name="scheduleHolidayMode"][value="once"]');
        if(once){once.checked=true;once.focus();}
        renderScheduleCalendar();
    }
    return true;
}
function scheduleYearSwitch(step){
    const y=scheduleYear;if(!y||y.busy)return;
    const dirty=scheduleYearDirtyYears();
    if(dirty.length&&!confirm(`${dirty.join('、')} 年的勾选尚未保存，切换年份后仍保留在本弹窗里，关闭弹窗时才会丢失。确定切换到 ${y.year+step} 年吗？`))return;
    y.year+=step;
    if(!y.base.has(y.year))y.base.set(y.year,scheduleYearDates(y.year));
    scheduleYearRender();
    $('scheduleYearBody').scrollTop=0;
}
// 某一年的勾选写回单月日历的草稿（同一条数据），并记为该年份新的原始状态
function scheduleYearApply(saved,year){
    scheduleDraft.dates=new Set([...[...scheduleDraft.dates].filter(day=>!day.startsWith(`${year}-`)),...saved]);
    scheduleYear.edits.set(year,new Set(saved));
    scheduleYear.base.set(year,new Set(saved));
}
async function scheduleYearSave(){
    const y=scheduleYear;if(!y||y.busy)return;
    const year=y.year,chosen=[...scheduleYearCurrent(year)].sort(),error=$('scheduleYearError');
    if(y.index===null){
        // 新增的覆盖行还没有落库：只写入表单草稿，随「保存截单与日历」一起提交
        scheduleYearApply(chosen,year);scheduleYearClose(true);
        $('scheduleFormGood').textContent=`已把 ${year} 年的 ${chosen.length} 个指定日期写入本次新增的日历，请点击「保存截单与日历」一并保存。`;
        return;
    }
    y.busy=true;error.textContent='';scheduleYearRender();
    try{
        const out=await api(`/c5/schedules/${y.index}/year`,{method:'PUT',body:JSON.stringify({revision:scheduleListing.revision,index:y.index,year,dates:chosen})});
        scheduleListing=out.listing;markChanged();
        scheduleYearApply(out.dates,year);
        y.busy=false;scheduleYearClose(true);
        $('scheduleFormGood').textContent=`${year} 年节假日已保存（新增 ${out.added} 天，移除 ${out.removed} 天），配置版本 ${out.listing.revision}。单月日历已同步。`;
    }catch(failure){
        // 保存失败：弹窗和勾选原样保留，可以直接重试
        y.busy=false;scheduleYearRender();error.textContent=failure.message;
    }
}
document.addEventListener('click',e=>{
    const modal=$('scheduleYearModal');if(!modal||!scheduleYear||!modal.classList.contains('show'))return;
    const target=e.target.closest('button');if(!target||!modal.contains(target)||target.disabled)return;
    const y=scheduleYear,selected=scheduleYearCurrent(y.year);
    if(target.dataset.yearStep){scheduleYearSwitch(Number(target.dataset.yearStep));return;}
    if(target.id==='scheduleYearCancel'){scheduleYearClose(false);return;}
    if(target.id==='scheduleYearSave'){scheduleYearSave();return;}
    if(target.id==='scheduleYearClear'){
        if(selected.size&&!confirm(`确定取消 ${y.year} 年已勾选的 ${selected.size} 个指定日期吗？每年重复的节假日不受影响。`))return;
        selected.clear();scheduleYearRender();$('scheduleYearClear').focus();return;
    }
    const day=target.dataset.yearDay;
    if(day){
        // 就地更新这一格，键盘焦点不丢
        selected.has(day)?selected.delete(day):selected.add(day);
        const {kind,status,once}=scheduleYearKind(day,selected);
        target.className=kind;target.setAttribute('aria-pressed',String(once));target.title=`${day} · ${status}`;
        scheduleYearCounts();
        return;
    }
    const workdays=Number(target.dataset.yearWorkdays),clear=Number(target.dataset.yearClear);
    if(workdays||clear){
        const month=workdays||clear,count=new Date(Date.UTC(y.year,month,0)).getUTCDate();
        if(clear&&[...selected].some(date=>date.startsWith(`${y.year}-${schedulePad(month)}-`))&&!confirm(`确定取消 ${y.year} 年 ${month} 月的全部指定日期吗？每年重复的节假日不受影响。`))return;
        for(let d=1;d<=count;d++){
            const date=`${y.year}-${schedulePad(month)}-${schedulePad(d)}`;
            if(clear)selected.delete(date);else if(!scheduleYearWeekend(date))selected.add(date);
        }
        scheduleYearRender();
        modal.querySelector(`[data-year-${workdays?'workdays':'clear'}="${month}"]`).focus();
    }
});
// 方向键在日期之间移动；Esc 只关本弹窗（不再连带关闭后面的编辑弹窗）
document.addEventListener('keydown',e=>{
    const modal=$('scheduleYearModal');if(!modal||!scheduleYear||!modal.classList.contains('show'))return;
    if(e.key==='Escape'){e.stopPropagation();scheduleYearClose(false);return;}
    const day=e.target.closest?.('[data-year-day]');if(!day)return;
    const buttons=[...modal.querySelectorAll('[data-year-day]')],moved={ArrowRight:1,ArrowLeft:-1,ArrowDown:7,ArrowUp:-7}[e.key];
    if(!moved)return;
    e.preventDefault();
    buttons[buttons.indexOf(day)+moved]?.focus();
},true);
