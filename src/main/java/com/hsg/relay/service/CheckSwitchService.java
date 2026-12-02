package com.hsg.relay.service;

import com.hsg.relay.domain.CheckSwitch;
import com.hsg.relay.repo.CheckSwitchRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Set;

@Service
public class CheckSwitchService {
    private static final Set<String> CODES = Set.of("C1", "C2", "C3", "C4", "C5", "C6", "C7", "C8", "C9", "C10");
    /** 打分项（开关只控制是否评分，不过滤候选）：C5 速度、C7 成本、C8 偏好、C9 履约。 */
    public static final Set<String> SCORING = Set.of("C5", "C7", "C8", "C9");
    private final CheckSwitchRepository repository;

    public CheckSwitchService(CheckSwitchRepository repository) {
        this.repository = repository;
    }

    public record State(String code, boolean enabled) {}

    public boolean enabled(String code) {
        validate(code);
        return repository.findById(code).map(row -> row.enabled).orElse(true);
    }

    public State get(String code) {
        return new State(code, enabled(code));
    }

    @Transactional
    public State save(String code, Boolean enabled) {
        validate(code);
        if (enabled == null) throw new IllegalArgumentException("启用状态必填");
        repository.save(new CheckSwitch(code, enabled));
        return new State(code, enabled);
    }

    private static void validate(String code) {
        if (!CODES.contains(code)) throw new IllegalArgumentException("不支持的校验项：" + code);
    }
}
