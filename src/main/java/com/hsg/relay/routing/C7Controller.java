package com.hsg.relay.routing;

import org.springframework.web.bind.annotation.*;
import org.springframework.http.ResponseEntity;

import java.util.Map;

@RestController
@RequestMapping("/api/c7")
public class C7Controller {
    private final C7Service service;

    public C7Controller(C7Service s) {
        service = s;
    }

    @GetMapping("/fees")
    public C7Service.Listing fees() {
        return service.fees();
    }

    @PutMapping("/fees")
    public C7Service.Listing save(@RequestBody C7Service.Save in) {
        return service.save(in);
    }

    @PostMapping("/fees/delete")
    public C7Service.Listing delete(@RequestBody C7Service.Delete in) {
        return service.delete(in);
    }

    /** C7 评分元数据：评分模式、字段定义（中文名 / 编码 / 作用域 / 类型 / 解析器 / 来源与依赖）、只读。 */
    @GetMapping("/metadata")
    public C7Service.Metadata metadata() {
        return service.metadata();
    }

    /** 全链路只读试算：走真实路由执行链路（C1–C10 + C7 元数据计算链路），不保存决策记录。 */
    @PostMapping("/simulate-chain")
    public RoutingService.Result simulateChain(@RequestBody RoutingService.Request in) {
        return service.simulateChain(in);
    }

    @PostMapping("/simulate")
    public C7Service.Simulation simulate(@RequestBody C7Service.Input in) {
        return service.simulate(in);
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    public ResponseEntity<?> invalid(Exception ex) {
        return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
    }
}
