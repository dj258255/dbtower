package io.dbtower.backup.internal;

import io.dbtower.operator.model.LogChain;
import io.dbtower.operator.model.MistakeKind;
import io.dbtower.operator.model.MistakePrivileges.Answer;
import io.dbtower.operator.model.RecoveryServerFacts;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 되돌릴 수 있는지의 판정 규칙(순수 함수). 근거가 모자라면 "되돌릴 수 있음" 쪽으로 가지 않는다.
 *
 * <p>근거는 DBTower의 백업 이력과 산출물, 서버 설정뿐이다. DBTower 밖의 백업(관리형 스냅샷, cron 덤프)은 보이지 않으므로
 * 없다고 단정할 수 없는 자리는 UNKNOWN으로 둔다.
 */
public final class RecoveryRules {

    public enum Level { POINT_IN_TIME, BACKUP_POINT, NONE, UNKNOWN, UNSUPPORTED }

    /** 설정·기록이 있다는 것(NOT_TESTED)과 실제로 복원해 본 것(VERIFIED)을 섞지 않는다 */
    public enum RestoreCheck { VERIFIED, NOT_TESTED, FAILED, NO_BACKUP }

    /** REMOTE는 이 노드에는 없고 원격 보관 위치만 기록돼 있다 */
    public enum Artifact { LOCAL, REMOTE, MISSING }

    public enum Source { LOGICAL, PHYSICAL }

    public record Anchor(LocalDateTime startedAt, LocalDateTime finishedAt, Artifact artifact, String verifyStatus) {
    }

    /** 물리 백업이 끝난 뒤 성공한 로그 수집. ends는 첫 수집과 마지막 수집의 산출물 가운데 하나라도 없으면 MISSING */
    public record Logs(LocalDateTime lastAt, Artifact ends, LogChain chain) {
    }

    public record Evidence(RecoveryServerFacts server, Anchor logical, Anchor physical, Logs logs) {
    }

    public record Recovery(Level level, Source source, LocalDateTime from, LocalDateTime until,
                           RestoreCheck restoreCheck, List<String> reasons) {
    }

    private RecoveryRules() {
    }

    public static Recovery judge(Evidence e, LocalDateTime now, int freshnessHours) {
        List<String> reasons = new ArrayList<>();
        Recovery physical = physicalRoute(e, now, freshnessHours, reasons);
        if (physical != null && physical.level() == Level.POINT_IN_TIME) {
            return physical;
        }
        Recovery logical = logicalRoute(e.logical(), reasons);
        Recovery best = later(logical, physical);
        if (best != null) {
            if (best.source() == Source.PHYSICAL && logical != null && logical.restoreCheck() == RestoreCheck.VERIFIED) {
                reasons.add("복원 검증한 논리 백업이 " + text(logical.until()) + " 시점에 따로 있습니다");
            }
            return new Recovery(best.level(), best.source(), best.from(), best.until(), best.restoreCheck(),
                    List.copyOf(reasons));
        }
        return noRoute(e, reasons);
    }

    /** 물리 백업 + WAL. 백업에 WAL을 담지 않으므로(-X none) WAL 없이는 복원 수단이 아니다 */
    private static Recovery physicalRoute(Evidence e, LocalDateTime now, int freshnessHours, List<String> reasons) {
        Anchor anchor = e.physical();
        if (!usable(anchor, "물리 백업", reasons)) {
            return null;
        }
        Logs logs = e.logs();
        if (logs == null) {
            reasons.add("물리 백업 뒤에 수집한 WAL이 없어 이 백업만으로는 복원할 수 없습니다");
            return null;
        }
        if (logs.ends() == Artifact.MISSING) {
            reasons.add("물리 백업 뒤 첫 WAL 또는 마지막 WAL의 산출물을 찾을 수 없습니다");
            return null;
        }
        if (logs.chain().status() != LogChain.Status.CONTIGUOUS) {
            reasons.add(logs.chain().detail() + ". WAL이 이어지는지 확인되지 않아 시점 복구로 치지 않습니다");
            return null;
        }
        String walLevel = e.server() == null ? null : e.server().walLevel();
        boolean logging = "replica".equals(walLevel) || "logical".equals(walLevel);
        if (!logging) {
            reasons.add(walLevel == null
                    ? "wal_level을 읽지 못해 지금의 변경이 WAL에 남는지 알 수 없습니다"
                    : "wal_level=" + walLevel + "이라 지금의 변경은 시점 복구에 쓸 수 없습니다");
        }
        boolean stale = logs.lastAt().isBefore(now.minusHours(freshnessHours));
        if (stale) {
            reasons.add("마지막 WAL 수집이 " + freshnessHours + "시간을 넘겼습니다. 그 뒤의 변경은 복원 범위 밖입니다");
        }
        if (!logging || stale) {
            return new Recovery(Level.BACKUP_POINT, Source.PHYSICAL, anchor.finishedAt(), logs.lastAt(),
                    RestoreCheck.NOT_TESTED, List.of());
        }
        reasons.add("마지막 WAL 수집(" + text(logs.lastAt()) + ") 뒤의 변경은 다음 수집이 성공해야 복원 범위에 들어옵니다");
        reasons.add("WAL 재생까지 해 본 검증은 DBTower에 없습니다");
        return new Recovery(Level.POINT_IN_TIME, Source.PHYSICAL, anchor.finishedAt(), logs.lastAt(),
                RestoreCheck.NOT_TESTED, List.copyOf(reasons));
    }

    private static Recovery logicalRoute(Anchor anchor, List<String> reasons) {
        if (!usable(anchor, "논리 백업", reasons)) {
            return null;
        }
        boolean verified = "VERIFIED".equals(anchor.verifyStatus());
        reasons.add("논리 백업은 그 시점으로만 돌아갑니다. " + text(anchor.startedAt()) + " 뒤의 변경은 잃습니다");
        if (!verified) {
            reasons.add("이 논리 백업은 복원해 본 기록이 없습니다");
        }
        return new Recovery(Level.BACKUP_POINT, Source.LOGICAL, anchor.startedAt(), anchor.startedAt(),
                verified ? RestoreCheck.VERIFIED : RestoreCheck.NOT_TESTED, List.of());
    }

    private static boolean usable(Anchor anchor, String label, List<String> reasons) {
        if (anchor == null) {
            return false;
        }
        if (anchor.artifact() == Artifact.MISSING) {
            reasons.add("마지막 " + label + "(" + text(anchor.startedAt())
                    + ")의 산출물이 이 노드에도 원격 보관 기록에도 없습니다");
            return false;
        }
        if ("FAILED".equals(anchor.verifyStatus())) {
            reasons.add("마지막 " + label + "(" + text(anchor.startedAt()) + ")는 복원 검증에 실패했습니다");
            return false;
        }
        return true;
    }

    private static Recovery later(Recovery a, Recovery b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return b.until().isAfter(a.until()) ? b : a;
    }

    private static Recovery noRoute(Evidence e, List<String> reasons) {
        if (e.logical() != null || e.physical() != null) {
            boolean failed = failed(e.logical()) || failed(e.physical());
            return new Recovery(Level.UNKNOWN, null, null, null,
                    failed ? RestoreCheck.FAILED : RestoreCheck.NOT_TESTED, List.copyOf(reasons));
        }
        reasons.add("DBTower 백업 이력에 성공한 전체 백업이 없습니다. DBTower 밖의 백업은 이 판정에 들어오지 않습니다");
        RecoveryServerFacts server = e.server();
        Level level = Level.NONE;
        if (server == null || server.walLevel() == null || server.archiveMode() == null) {
            reasons.add("서버의 백업 관련 설정을 읽지 못했습니다");
            level = Level.UNKNOWN;
        } else if (server.managedService() != null) {
            reasons.add(server.managedService() + "로 보입니다. 서비스의 자동 백업은 SQL로 확인할 수 없습니다");
            level = Level.UNKNOWN;
        } else if (!"off".equals(server.archiveMode()) || Boolean.TRUE.equals(server.serverArchiving())) {
            reasons.add("서버가 자체 WAL 아카이빙을 씁니다. 짝이 되는 베이스 백업이 있는지는 DBTower가 알 수 없습니다");
            level = Level.UNKNOWN;
        }
        return new Recovery(level, null, null, null, RestoreCheck.NO_BACKUP, List.copyOf(reasons));
    }

    private static boolean failed(Anchor anchor) {
        return anchor != null && "FAILED".equals(anchor.verifyStatus());
    }

    /** 계정들 가운데 하나라도 낼 수 있으면 YES, 못 읽은 계정이 있으면 UNKNOWN */
    public static Answer combine(List<Answer> answers) {
        if (answers.contains(Answer.YES)) {
            return Answer.YES;
        }
        return answers.isEmpty() || answers.contains(Answer.UNKNOWN) ? Answer.UNKNOWN : Answer.NO;
    }

    /** 실수 종류마다 되돌리는 방법. 수단이 확인되지 않으면 null */
    public static String method(MistakeKind kind, Recovery r) {
        if (r.source() == null) {
            return null;
        }
        if (r.source() == Source.PHYSICAL) {
            return "클러스터 전체를 별도 디렉터리에 복원한 뒤 " + (kind == MistakeKind.DROP_DATABASE
                    ? "지운 데이터베이스를 덤프해 옮깁니다" : "필요한 데이터를 옮깁니다");
        }
        return kind == MistakeKind.DROP_DATABASE
                ? "데이터베이스를 새로 만들고 덤프를 적재합니다. 롤과 데이터베이스 단위 설정·권한은 덤프에 없습니다"
                : "덤프를 별도 데이터베이스에 적재한 뒤 필요한 표와 행을 옮깁니다";
    }

    private static String text(LocalDateTime at) {
        return at.toString().replace('T', ' ').substring(0, 16);
    }
}
