package com.hsg.relay.nostro;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
@RequestMapping("/api/nostro")
public class NostroController {
    private final NostroSyncService service;
    public NostroController(NostroSyncService service) { this.service=service; }

    @GetMapping("/snapshots")
    public java.util.List<NostroSnapshot> snapshots() { return service.snapshots(); }

    @GetMapping("/{providerCode}")
    public Map<String,Object> detail(@PathVariable String providerCode) {
        return Map.of("config",service.config(providerCode),"snapshots",service.snapshots(providerCode),"logs",service.logs(providerCode));
    }
    @PutMapping("/{providerCode}/config")
    public NostroSyncConfig config(@PathVariable String providerCode,@RequestBody NostroSyncService.ConfigUpdate update) {
        return service.update(providerCode,update);
    }
    @PostMapping("/{providerCode}/sync")
    public NostroSyncLog sync(@PathVariable String providerCode) { return service.sync(providerCode); }
    @PostMapping("/{providerCode}/manual")
    public Map<String,Boolean> manual(@PathVariable String providerCode,@RequestBody NostroBalanceAdapter.BalanceResult row) {
        if (!providerCode.equals(row.providerCode())) throw new IllegalArgumentException("合作方编码不一致");
        return Map.of("updated",service.saveManual(row));
    }
    @ExceptionHandler({IllegalArgumentException.class,IllegalStateException.class})
    public ResponseEntity<?> invalid(Exception error) { return ResponseEntity.badRequest().body(Map.of("error",error.getMessage())); }
}
