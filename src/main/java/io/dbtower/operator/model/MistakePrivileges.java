package io.dbtower.operator.model;

import java.util.EnumMap;
import java.util.Map;

/**
 * 계정 하나가 등록 DB에서 실수 종류별로 그 실수를 낼 수 있는가.
 * 못 읽었으면 UNKNOWN이다. NO로 채우면 "안전하다"로 읽힌다.
 *
 * @param account 서버가 알려 준 접속 계정 이름(못 읽었으면 null)
 */
public record MistakePrivileges(String account, Map<MistakeKind, Capability> byKind) {

    public enum Answer { YES, NO, UNKNOWN }

    /** @param evidence 판단 근거(어떤 표의 권한인지, 왜 못 읽었는지) */
    public record Capability(Answer answer, String evidence) {
    }

    public Capability of(MistakeKind kind) {
        return byKind.getOrDefault(kind, new Capability(Answer.UNKNOWN, "읽지 못했습니다"));
    }

    public static MistakePrivileges unknown(String account, String reason) {
        Map<MistakeKind, Capability> all = new EnumMap<>(MistakeKind.class);
        for (MistakeKind kind : MistakeKind.values()) {
            all.put(kind, new Capability(Answer.UNKNOWN, reason));
        }
        return new MistakePrivileges(account, all);
    }
}
