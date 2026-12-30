package io.dbtower.operator.internal;

import io.dbtower.operator.model.LogChain;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class PostgresWalChainTest {

    private static final Instant BASE = Instant.parse("2026-09-30T00:00:00Z");
    private static final Instant OLD = BASE.minusSeconds(3600);
    private static final Instant NEW = BASE.plusSeconds(3600);

    private static LogChain.Status status(Map<String, Instant> segments) {
        return PostgresOperator.walChain(segments, BASE, Optional.empty()).status();
    }

    @Test
    void 백업_전_세그먼트부터_번호가_이어지면_연속이고_로그_번호가_넘어가는_자리도_이어진다() {
        assertThat(status(Map.of("0000000100000000000000FF", OLD, "000000010000000100000000", NEW)))
                .isEqualTo(LogChain.Status.CONTIGUOUS);
    }

    @Test
    void 백업_전_세그먼트가_없으면_시작_세그먼트가_있는지_알_수_없다() {
        assertThat(status(Map.of("000000010000000000000007", NEW, "000000010000000000000008", NEW)))
                .isEqualTo(LogChain.Status.UNCONFIRMED);
    }

    @Test
    void 기준_시각_뒤_세그먼트_앞이_비면_끊긴_것이다() {
        assertThat(status(Map.of("000000010000000000000001", OLD, "000000010000000000000003", NEW)))
                .isEqualTo(LogChain.Status.GAP);
        assertThat(status(Map.of("000000010000000000000001", NEW, "000000020000000000000002", NEW)))
                .isEqualTo(LogChain.Status.GAP);
    }

    @Test
    void 백업_전에_생긴_빈_자리는_따지지_않는다() {
        assertThat(status(Map.of("000000010000000000000001", OLD, "000000010000000000000005", OLD,
                "000000010000000000000006", NEW))).isEqualTo(LogChain.Status.CONTIGUOUS);
    }

    @Test
    void 백업_뒤_파일이_없으면_확인_못_함이다() {
        assertThat(status(Map.of())).isEqualTo(LogChain.Status.UNCONFIRMED);
        assertThat(status(Map.of("000000010000000000000001", OLD))).isEqualTo(LogChain.Status.UNCONFIRMED);
    }

    @Test
    void 시작_세그먼트를_알면_그_앞의_빈_자리는_상관없고_시작이_빠지면_끊긴_것이다() {
        Map<String, Instant> segments = Map.of("000000010000000000000005", OLD, "000000010000000000000007", NEW,
                "000000010000000000000008", NEW);
        assertThat(PostgresOperator.walChain(segments, BASE, Optional.of("000000010000000000000007")).status())
                .isEqualTo(LogChain.Status.CONTIGUOUS);
        assertThat(PostgresOperator.walChain(segments, BASE, Optional.of("000000010000000000000006")).status())
                .isEqualTo(LogChain.Status.GAP);
    }

    @Test
    void tar_앞의_backup_label에서_시작_세그먼트를_읽고_tar가_아니면_읽지_않는다(@TempDir Path dir) throws IOException {
        byte[] label = "START WAL LOCATION: 0/7000028 (file 000000010000000000000007)\n"
                .getBytes(StandardCharsets.US_ASCII);
        byte[] tar = new byte[1024];
        put(tar, 0, "backup_label");
        put(tar, 124, String.format("%011o", label.length));
        put(tar, 257, "ustar");
        System.arraycopy(label, 0, tar, 512, label.length);

        assertThat(PostgresOperator.backupStartSegment(Files.write(dir.resolve("base.tar"), tar).toString()))
                .contains("000000010000000000000007");
        assertThat(PostgresOperator.backupStartSegment(Files.writeString(dir.resolve("enc"), "DBTENC1\n").toString()))
                .isEmpty();
    }

    private static void put(byte[] tar, int offset, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, tar, offset, bytes.length);
    }
}
