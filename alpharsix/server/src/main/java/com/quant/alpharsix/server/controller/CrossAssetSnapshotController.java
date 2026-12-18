package com.quant.alpharsix.server.controller;

import com.quant.alpharsix.server.service.CrossAssetSnapshotService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Reads a separate authorized cross-asset snapshot, never recalculating the XAUUSD publication. */
@RestController
public final class CrossAssetSnapshotController {
    private final CrossAssetSnapshotService service;

    public CrossAssetSnapshotController(CrossAssetSnapshotService service) {
        this.service = service;
    }

    @GetMapping("/api/cross-assets/snapshot")
    public ResponseEntity<CrossAssetSnapshotService.Snapshot> snapshot() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.read());
    }
}
