package com.hsg.relay.routing;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/calendar")
public class SystemCalendarController {
    private final SystemCalendarService service;

    public SystemCalendarController(SystemCalendarService service) { this.service = service; }

    @GetMapping
    public SystemCalendarService.Calendar get() { return service.get(); }

    @PutMapping
    public SystemCalendarService.Calendar save(@RequestBody SystemCalendarService.Save input) { return service.save(input); }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    public ResponseEntity<?> invalid(Exception ex) {
        return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
    }
}
