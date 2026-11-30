package com.hsg.relay.routing;

import org.springframework.web.bind.annotation.*;
import org.springframework.http.ResponseEntity;

import java.util.Map;

@RestController
@RequestMapping("/api/c5")
public class C5Controller {
    private final C5Service service;

    public C5Controller(C5Service s) {
        service = s;
    }

    @GetMapping("/schedules")
    public C3Service.Listing list() {
        return service.list();
    }

    @PutMapping("/schedules")
    public C3Service.Listing save(@RequestBody C5Service.Save in) {
        return service.save(in);
    }

    /** 全年日历批量保存：只替换该覆盖行某一年的指定日期，其它年份和每年重复规则不变。 */
    @PutMapping("/schedules/{index}/year")
    public C5Service.YearSaved saveYear(@PathVariable Integer index, @RequestBody C5Service.YearHolidays in) {
        if (in != null && in.index() == null) in = new C5Service.YearHolidays(in.revision(), index, in.year(), in.dates());
        if (in == null || !index.equals(in.index())) throw new IllegalArgumentException("覆盖行不一致");
        return service.saveYear(in);
    }

    @PostMapping("/simulate")
    public C5Service.Simulation simulate(@RequestBody C5Service.Input in) {
        return service.simulate(in);
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    public ResponseEntity<?> invalid(Exception ex) {
        return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
    }
}
