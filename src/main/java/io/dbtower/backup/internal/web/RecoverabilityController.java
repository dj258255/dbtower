package io.dbtower.backup.internal.web;

import io.dbtower.backup.internal.RecoverabilityReport;
import io.dbtower.backup.internal.RecoverabilityService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * 실수 종류별로 되돌릴 수 있는지 — 읽기 전용. 저장된 콘솔 계정으로 대상에 접속하고 계정 권한 형상을 담아
 * OPERATOR부터 연다(SecurityConfig).
 */
@RestController
public class RecoverabilityController {

    private final RecoverabilityService service;

    public RecoverabilityController(RecoverabilityService service) {
        this.service = service;
    }

    @GetMapping("/api/instances/{id}/recoverability")
    public RecoverabilityReport recoverability(@PathVariable Long id) {
        return service.report(id);
    }
}
