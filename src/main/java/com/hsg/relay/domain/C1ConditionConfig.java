package com.hsg.relay.domain;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;

/** C1 页面维护的全局过滤触发条件；不隶属于某一条合作方准入规则。 */
@Entity
public class C1ConditionConfig {
    @Id
    public Long id = 1L;
    @Lob
    public String conditionJson;
    /** null represents the legacy default: partner appetite validation is enabled. */
    public Boolean appetiteCheckEnabled;
    /** 是否由执行器直接校验合作方详情「客户排除管理」里的有效排除记录；null 代表升级前的配置：不校验（保持原有行为）。 */
    public Boolean exclusionCheckEnabled;
    public int versionNo = 1;
}
