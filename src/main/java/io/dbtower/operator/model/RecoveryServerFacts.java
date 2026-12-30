package io.dbtower.operator.model;

/**
 * 시점 복구를 좌우하는 대상 서버의 설정. 읽지 못한 값은 null이다.
 *
 * @param walLevel          서버가 남기는 로그 수준
 * @param archiveMode       서버 자체 아카이빙 설정(DBTower의 로그 수집과는 별개)
 * @param serverArchiving   서버 아카이버가 성공한 기록이 있는가
 * @param managedService    관리형 서비스로 보이는 흔적의 이름(없으면 null). 그쪽 자동 백업은 SQL로 보이지 않는다
 */
public record RecoveryServerFacts(String walLevel, String archiveMode, Boolean serverArchiving,
                                  String managedService) {

    public static RecoveryServerFacts unread() {
        return new RecoveryServerFacts(null, null, null, null);
    }
}
