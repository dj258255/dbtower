package io.dbtower.backup.internal;

import io.dbtower.audit.AuditTrail;
import io.dbtower.backup.internal.RecoverabilityReport.AccountAnswer;
import io.dbtower.backup.internal.RecoverabilityReport.AccountPurpose;
import io.dbtower.backup.internal.RecoveryRules.Anchor;
import io.dbtower.backup.internal.RecoveryRules.Artifact;
import io.dbtower.backup.internal.domain.BackupRun;
import io.dbtower.backup.internal.persistence.BackupRunRepository;
import io.dbtower.operator.DbmsOperator;
import io.dbtower.operator.DbmsOperatorFactory;
import io.dbtower.operator.model.BackupPolicy.BackupType;
import io.dbtower.operator.model.MistakeKind;
import io.dbtower.operator.model.MistakePrivileges;
import io.dbtower.operator.model.RecoveryServerFacts;
import io.dbtower.registry.ConsoleCredential;
import io.dbtower.registry.ConsoleCredentialService;
import io.dbtower.registry.CredentialPurpose;
import io.dbtower.registry.DatabaseInstance;
import io.dbtower.registry.RegistryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 근거(서버 설정, 계정 권한, 백업 이력과 산출물)를 모아 {@link RecoveryRules}에 넘긴다.
 * 대상 DB에서는 읽기만 한다. 백업이나 복원 검증을 실행하지 않는다.
 */
@Service
public class RecoverabilityService {

    private static final Logger log = LoggerFactory.getLogger(RecoverabilityService.class);

    private final RegistryService registryService;
    private final ConsoleCredentialService credentials;
    private final DbmsOperatorFactory operatorFactory;
    private final BackupRunRepository runRepository;
    private final AuditTrail auditTrail;
    private final int freshnessHours;

    public RecoverabilityService(RegistryService registryService, ConsoleCredentialService credentials,
                                 DbmsOperatorFactory operatorFactory, BackupRunRepository runRepository,
                                 AuditTrail auditTrail,
                                 @Value("${dbtower.backup.freshness-hours:24}") int freshnessHours) {
        this.registryService = registryService;
        this.credentials = credentials;
        this.operatorFactory = operatorFactory;
        this.runRepository = runRepository;
        this.auditTrail = auditTrail;
        this.freshnessHours = freshnessHours;
    }

    public RecoverabilityReport report(Long instanceId) {
        DatabaseInstance instance = registryService.findById(instanceId); // 팀 범위 밖이면 404
        DbmsOperator operator = operatorFactory.create(instance);
        LocalDateTime now = LocalDateTime.now();

        Optional<RecoveryServerFacts> server;
        try {
            server = operator.recoveryServerFacts();
        } catch (RuntimeException e) {
            log.warn("복구 설정 조회 실패 instance={} cause={}", instance.getName(), e.getMessage());
            server = Optional.of(RecoveryServerFacts.unread());
        }
        if (server.isEmpty()) {
            return unsupported(instance, now);
        }

        Optional<BackupRun> logical = latest(instanceId, BackupType.FULL);
        Optional<BackupRun> physical = latest(instanceId, BackupType.PHYSICAL);
        RecoveryRules.Logs logs = physical.map(p -> logsAfter(instanceId, p, operator)).orElse(null);
        RecoveryRules.Recovery recovery = RecoveryRules.judge(new RecoveryRules.Evidence(server.get(),
                logical.map(RecoverabilityService::anchor).orElse(null),
                physical.map(RecoverabilityService::anchor).orElse(null),
                logs), now, freshnessHours);

        Map<AccountPurpose, MistakePrivileges> accounts = accounts(instance, operator);
        List<RecoverabilityReport.Mistake> mistakes = new ArrayList<>();
        for (MistakeKind kind : MistakeKind.values()) {
            List<AccountAnswer> answers = accounts.entrySet().stream()
                    .map(a -> new AccountAnswer(a.getKey(), a.getValue().of(kind).answer(),
                            a.getValue().of(kind).evidence()))
                    .toList();
            mistakes.add(new RecoverabilityReport.Mistake(kind,
                    RecoveryRules.combine(answers.stream().map(AccountAnswer::answer).toList()), answers,
                    recovery.level(), recovery.from(), recovery.until(), recovery.restoreCheck(),
                    RecoveryRules.method(kind, recovery), recovery.reasons()));
        }
        return new RecoverabilityReport(instanceId, true,
                "권한은 여기 나온 계정만, 등록 DB 안에서 확인합니다. 애플리케이션 계정, DBA 계정, SECURITY DEFINER 함수를 거치는 길은 보지 않습니다.",
                now,
                new RecoverabilityReport.Backups(
                        logical.map(BackupRun::getStartedAt).orElse(null),
                        logical.map(BackupRun::getVerifyStatus).orElse(null),
                        physical.map(BackupRun::getStartedAt).orElse(null),
                        physical.map(BackupRun::getVerifyStatus).orElse(null),
                        latest(instanceId, BackupType.LOG).map(BackupRun::getStartedAt).orElse(null)),
                mistakes);
    }

    private RecoverabilityReport unsupported(DatabaseInstance instance, LocalDateTime now) {
        String note = instance.getType() + "은 이 판정을 지원하지 않습니다. 지금은 PostgreSQL만 판정합니다.";
        List<RecoverabilityReport.Mistake> mistakes = new ArrayList<>();
        for (MistakeKind kind : MistakeKind.values()) {
            mistakes.add(new RecoverabilityReport.Mistake(kind, MistakePrivileges.Answer.UNKNOWN, List.of(),
                    RecoveryRules.Level.UNSUPPORTED, null, null, null, null, List.of(note)));
        }
        return new RecoverabilityReport(instance.getId(), false, note, now, null, mistakes);
    }

    /** 모니터 계정은 늘 확인하고, 콘솔 계정은 등록된 것만 확인한다 */
    private Map<AccountPurpose, MistakePrivileges> accounts(DatabaseInstance instance, DbmsOperator operator) {
        Map<AccountPurpose, MistakePrivileges> accounts = new LinkedHashMap<>();
        accounts.put(AccountPurpose.MONITOR, operator.mistakePrivileges(null, null));
        List<String> used = new ArrayList<>();
        for (CredentialPurpose purpose : CredentialPurpose.values()) {
            AccountPurpose label = AccountPurpose.valueOf(purpose.name());
            try {
                Optional<ConsoleCredential> credential = credentials.find(instance.getId(), purpose);
                if (credential.isPresent()) {
                    accounts.put(label, operator.mistakePrivileges(purpose, credential.get()));
                    used.add(purpose.name());
                }
            } catch (RuntimeException e) {
                log.warn("콘솔 계정 확인 실패 instance={} purpose={} cause={}", instance.getName(), purpose,
                        e.getMessage());
                accounts.put(label, MistakePrivileges.unknown(null, "저장된 콘솔 계정을 읽지 못했습니다"));
            }
        }
        if (!used.isEmpty()) {
            // 조회(GET)는 인터셉터가 남기지 않는다. 저장된 콘솔 계정으로 대상에 접속한 사실은 누가 시켰는지 남긴다
            auditTrail.record("GET /api/instances/" + instance.getId() + "/recoverability 콘솔 계정 접속 "
                    + String.join(",", used), instance.getId(), 200);
        }
        return accounts;
    }

    private Optional<BackupRun> latest(Long instanceId, BackupType type) {
        return runRepository.findTopByInstanceIdAndBackupTypeAndStatusOrderByStartedAtDesc(
                instanceId, type.name(), BackupRun.Status.SUCCESS);
    }

    private RecoveryRules.Logs logsAfter(Long instanceId, BackupRun physical, DbmsOperator operator) {
        // 베이스 백업이 끝난 뒤의 수집이어야 백업 구간의 WAL이 전부 들어 있다
        List<BackupRun> logs = runRepository.findByInstanceIdAndBackupTypeAndStatusAndStartedAtAfterOrderByStartedAtAsc(
                instanceId, BackupType.LOG.name(), BackupRun.Status.SUCCESS, anchor(physical).finishedAt());
        if (logs.isEmpty()) {
            return null;
        }
        Artifact ends = artifact(logs.getFirst()) == Artifact.MISSING ? Artifact.MISSING : artifact(logs.getLast());
        return new RecoveryRules.Logs(logs.getLast().getStartedAt(), ends,
                operator.logChain(physical.getLocation(), physical.getStartedAt()));
    }

    private static Anchor anchor(BackupRun run) {
        return new Anchor(run.getStartedAt(), run.getStartedAt().plus(Duration.ofMillis(run.getDurationMs())),
                artifact(run), run.getVerifyStatus());
    }

    private static Artifact artifact(BackupRun run) {
        if (run.getLocation() != null && Files.isRegularFile(Path.of(run.getLocation()))) {
            return Artifact.LOCAL;
        }
        return run.getRemoteLocation() != null ? Artifact.REMOTE : Artifact.MISSING;
    }
}
