package io.dbtower.backup.internal;

import io.dbtower.backup.internal.RecoveryRules.Anchor;
import io.dbtower.backup.internal.RecoveryRules.Artifact;
import io.dbtower.backup.internal.RecoveryRules.Evidence;
import io.dbtower.backup.internal.RecoveryRules.Level;
import io.dbtower.backup.internal.RecoveryRules.Logs;
import io.dbtower.backup.internal.RecoveryRules.Recovery;
import io.dbtower.backup.internal.RecoveryRules.RestoreCheck;
import io.dbtower.backup.internal.RecoveryRules.Source;
import io.dbtower.operator.model.LogChain;
import io.dbtower.operator.model.MistakePrivileges.Answer;
import io.dbtower.operator.model.RecoveryServerFacts;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RecoveryRulesTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 9, 30, 12, 0);
    private static final RecoveryServerFacts REPLICA = new RecoveryServerFacts("replica", "off", false, null);
    private static final LogChain OK = new LogChain(LogChain.Status.CONTIGUOUS, "이어짐");

    private static Anchor anchor(int hoursAgo, Artifact artifact, String verify) {
        LocalDateTime at = NOW.minusHours(hoursAgo);
        return new Anchor(at, at.plusMinutes(5), artifact, verify);
    }

    private static Logs logs(int hoursAgo) {
        return new Logs(NOW.minusHours(hoursAgo), Artifact.LOCAL, OK);
    }

    private static Recovery judge(RecoveryServerFacts server, Anchor logical, Anchor physical, Logs logs) {
        return RecoveryRules.judge(new Evidence(server, logical, physical, logs), NOW, 24);
    }

    @Test
    void 물리_백업과_이어지는_최근_WAL과_replica면_시점_복구이고_복원_검증은_안_한_것이다() {
        Recovery r = judge(REPLICA, null, anchor(10, Artifact.LOCAL, null), logs(1));
        assertThat(r.level()).isEqualTo(Level.POINT_IN_TIME);
        assertThat(r.until()).isEqualTo(NOW.minusHours(1));
        assertThat(r.restoreCheck()).isEqualTo(RestoreCheck.NOT_TESTED);
    }

    @Test
    void 물리_백업만_있고_WAL이_없으면_되돌릴_수_있음이_아니다() {
        Recovery r = judge(REPLICA, null, anchor(10, Artifact.LOCAL, null), null);
        assertThat(r.level()).isEqualTo(Level.UNKNOWN);
    }

    @Test
    void WAL이_끊겼거나_연속성을_못_보면_시점_복구가_아니다() {
        for (LogChain.Status status : List.of(LogChain.Status.GAP, LogChain.Status.UNCONFIRMED)) {
            Recovery r = judge(REPLICA, null, anchor(10, Artifact.LOCAL, null),
                    new Logs(NOW.minusHours(1), Artifact.LOCAL, new LogChain(status, "확인 안 됨")));
            assertThat(r.level()).as(status.name()).isEqualTo(Level.UNKNOWN);
        }
    }

    @Test
    void 첫_WAL이나_마지막_WAL_산출물이_없으면_시점_복구가_아니다() {
        Recovery r = judge(REPLICA, null, anchor(10, Artifact.LOCAL, null),
                new Logs(NOW.minusHours(1), Artifact.MISSING, OK));
        assertThat(r.level()).isEqualTo(Level.UNKNOWN);
    }

    @Test
    void wal_level을_못_읽었거나_minimal이면_수집_시점까지만이다() {
        for (RecoveryServerFacts server : List.of(RecoveryServerFacts.unread(),
                new RecoveryServerFacts("minimal", "off", false, null))) {
            Recovery r = judge(server, null, anchor(10, Artifact.LOCAL, null), logs(1));
            assertThat(r.level()).isEqualTo(Level.BACKUP_POINT);
        }
    }

    @Test
    void WAL_수집이_오래되면_시점_복구가_아니라_그_시점까지다() {
        Recovery r = judge(REPLICA, null, anchor(100, Artifact.LOCAL, null), logs(25));
        assertThat(r.level()).isEqualTo(Level.BACKUP_POINT);
        assertThat(r.until()).isEqualTo(NOW.minusHours(25));
    }

    @Test
    void 논리_백업은_백업_시점까지고_복원_검증_여부를_따로_낸다() {
        Recovery tested = judge(REPLICA, anchor(3, Artifact.LOCAL, "VERIFIED"), null, null);
        Recovery untested = judge(REPLICA, anchor(3, Artifact.REMOTE, "UNSUPPORTED"), null, null);
        assertThat(tested.level()).isEqualTo(Level.BACKUP_POINT);
        assertThat(tested.restoreCheck()).isEqualTo(RestoreCheck.VERIFIED);
        assertThat(untested.restoreCheck()).isEqualTo(RestoreCheck.NOT_TESTED);
    }

    @Test
    void 산출물이_없거나_검증에_실패한_백업은_수단으로_치지_않는다() {
        Recovery missing = judge(REPLICA, anchor(3, Artifact.MISSING, "VERIFIED"), null, null);
        Recovery failed = judge(REPLICA, anchor(3, Artifact.LOCAL, "FAILED"), null, null);
        assertThat(missing.level()).isEqualTo(Level.UNKNOWN);
        assertThat(failed.level()).isEqualTo(Level.UNKNOWN);
        assertThat(failed.restoreCheck()).isEqualTo(RestoreCheck.FAILED);
    }

    @Test
    void 물리_경로가_수집_시점까지면_더_최근인_쪽을_고른다() {
        Recovery r = judge(REPLICA, anchor(2, Artifact.LOCAL, null), anchor(100, Artifact.LOCAL, null), logs(30));
        assertThat(r.source()).isEqualTo(Source.LOGICAL);
        assertThat(r.until()).isEqualTo(NOW.minusHours(2));
    }

    @Test
    void 백업이_없고_설정을_다_읽은_자체_호스팅이면_수단_없음이다() {
        assertThat(judge(REPLICA, null, null, null).level()).isEqualTo(Level.NONE);
    }

    @Test
    void 백업이_없어도_관리형이거나_설정을_못_읽었거나_서버가_아카이빙하면_알_수_없음이다() {
        for (RecoveryServerFacts server : List.of(RecoveryServerFacts.unread(),
                new RecoveryServerFacts("replica", null, false, null),
                new RecoveryServerFacts("replica", "off", false, "Amazon RDS/Aurora"),
                new RecoveryServerFacts("replica", "on", false, null),
                new RecoveryServerFacts("replica", "off", true, null))) {
            assertThat(judge(server, null, null, null).level()).as(server.toString()).isEqualTo(Level.UNKNOWN);
        }
    }

    @Test
    void 계정_판정은_하나라도_가능하면_가능이고_못_읽은_계정이_있으면_알_수_없음이다() {
        assertThat(RecoveryRules.combine(List.of(Answer.NO, Answer.UNKNOWN, Answer.YES))).isEqualTo(Answer.YES);
        assertThat(RecoveryRules.combine(List.of(Answer.NO, Answer.UNKNOWN))).isEqualTo(Answer.UNKNOWN);
        assertThat(RecoveryRules.combine(List.of(Answer.NO, Answer.NO))).isEqualTo(Answer.NO);
        assertThat(RecoveryRules.combine(List.of())).isEqualTo(Answer.UNKNOWN);
    }
}
