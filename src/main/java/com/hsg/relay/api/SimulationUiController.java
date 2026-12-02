package com.hsg.relay.api;

import com.hsg.relay.service.SimulationUiService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 页面展示开关：各校验页的模拟 / 试算 / 回放入口是否显示（来源 application.yml 的 hsg.simulation）。 */
@RestController
@RequestMapping("/api/ui")
public class SimulationUiController {
    private final SimulationUiService service;

    public SimulationUiController(SimulationUiService service) {
        this.service = service;
    }

    @GetMapping("/simulation")
    public SimulationUiService.State simulation() {
        return service.state();
    }
}
