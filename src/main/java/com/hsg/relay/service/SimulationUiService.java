package com.hsg.relay.service;

import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 各校验页（C1–C9）「模拟 / 试算 / 回放」入口的显示开关，只控制页面展示，不拦截 /simulate 接口。
 * <p>
 * hsg.simulation.enabled 是总开关；hsg.simulation.checks.C5 = true / false 可单独覆盖某一页（未配置的页跟随总开关）。
 */
@Service
public class SimulationUiService {
    static final List<String> CODES = List.of("C1", "C2", "C3", "C4", "C5", "C6", "C7", "C8", "C9");

    private final boolean enabled;
    private final Map<String, Boolean> overrides;

    public SimulationUiService(@Value("${hsg.simulation.enabled:true}") boolean enabled, Environment environment) {
        this.enabled = enabled;
        this.overrides = new LinkedHashMap<>();
        Map<String, Boolean> configured = Binder.get(environment)
                .bind("hsg.simulation.checks", Bindable.mapOf(String.class, Boolean.class)).orElse(Map.of());
        for (String code : CODES) {
            Boolean value = configured.get(code);
            if (value != null) this.overrides.put(code, value);
        }
    }

    /** 某一页是否展示模拟入口。 */
    public boolean shown(String code) {
        Boolean override = overrides.get(code);
        return override != null ? override : enabled;
    }

    public record State(boolean enabled, Map<String, Boolean> overrides, Map<String, Boolean> shown) {}

    public State state() {
        Map<String, Boolean> shown = new LinkedHashMap<>();
        for (String code : CODES) shown.put(code, shown(code));
        return new State(enabled, overrides, shown);
    }
}
