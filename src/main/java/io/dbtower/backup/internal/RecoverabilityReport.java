package io.dbtower.backup.internal;

import io.dbtower.operator.model.MistakeKind;
import io.dbtower.operator.model.MistakePrivileges.Answer;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 인스턴스 하나의 "실수했을 때 되돌릴 수 있는지". 계정 이름은 싣지 않고 용도만 싣는다.
 * 콘솔 계정 조회는 ADMIN 전용이고 이 응답은 OPERATOR부터 본다.
 */
public record RecoverabilityReport(Long instanceId, boolean supported, String note, LocalDateTime checkedAt,
                                   Backups backups, List<Mistake> mistakes) {

    /** 판정에 쓴 마지막 성공 백업 시각. 없으면 null */
    public record Backups(LocalDateTime lastLogicalAt, String logicalVerify,
                          LocalDateTime lastPhysicalAt, String physicalVerify, LocalDateTime lastLogAt) {
    }

    public enum AccountPurpose { MONITOR, READ, WRITE }

    public record AccountAnswer(AccountPurpose purpose, Answer answer, String evidence) {
    }

    public record Mistake(MistakeKind kind, Answer canHappen, List<AccountAnswer> accounts,
                          RecoveryRules.Level recovery, LocalDateTime from, LocalDateTime until,
                          RecoveryRules.RestoreCheck restoreCheck, String method, List<String> reasons) {
    }
}
