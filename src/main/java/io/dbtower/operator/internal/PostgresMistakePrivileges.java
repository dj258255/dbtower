package io.dbtower.operator.internal;

import io.dbtower.operator.model.MistakeKind;
import io.dbtower.operator.model.MistakePrivileges;
import io.dbtower.operator.model.MistakePrivileges.Answer;
import io.dbtower.operator.model.MistakePrivileges.Capability;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.EnumMap;
import java.util.Map;

/**
 * PostgreSQL 계정의 실효 권한을 서버의 has_*_privilege·pg_has_role에 물어 읽는다(카탈로그 조회만).
 *
 * <p>직접 가진 권한만 보지 않고 SET ROLE로 옮겨 갈 수 있는 롤(MEMBER)까지 본다. NOINHERIT 롤 뒤의 권한을 "없음"으로
 * 내면 실수를 낼 수 있는 계정이 안전해 보인다. 넓게 잡는 쪽이 이 판정에서는 안전하다.
 */
final class PostgresMistakePrivileges {

    private static final int TIMEOUT_SECONDS = 10;

    private static final String IDENTITY = """
            SELECT current_user AS account,
                   EXISTS (SELECT 1 FROM pg_catalog.pg_roles r
                            WHERE r.rolsuper AND pg_catalog.pg_has_role(current_user, r.oid, 'MEMBER')) AS superuser
            """;

    private static final String USER_TABLES = """
              FROM pg_catalog.pg_class c
              JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
             WHERE n.nspname <> 'information_schema' AND n.nspname NOT LIKE 'pg\\_%'
            """;

    private static final String REACHABLE_ROLE = """
            SELECT n.nspname || '.' || c.relname
            """ + USER_TABLES + """
               AND {relation}
               AND EXISTS (SELECT 1 FROM pg_catalog.pg_roles r
                            WHERE pg_catalog.pg_has_role(current_user, r.oid, 'MEMBER')
                              AND pg_catalog.has_schema_privilege(r.oid, n.oid, 'USAGE')
                              AND ({privilege}))
             ORDER BY 1 LIMIT 1
            """;

    /** 뷰는 갱신 가능할 때만 본다(비트 4=UPDATE, 16=DELETE). 뷰 권한으로 밑의 표가 바뀐다 */
    private static final String UPDATE_DELETE = reachableRole(
            "(c.relkind IN ('r', 'p', 'f') OR (c.relkind = 'v' AND pg_catalog.pg_relation_is_updatable(c.oid, true) & 20 <> 0))",
            "pg_catalog.has_table_privilege(r.oid, c.oid, 'UPDATE') OR pg_catalog.has_table_privilege(r.oid, c.oid, 'DELETE') "
                    + "OR pg_catalog.has_any_column_privilege(r.oid, c.oid, 'UPDATE')");

    private static final String TRUNCATE = reachableRole(
            "c.relkind IN ('r', 'p', 'f')", "pg_catalog.has_table_privilege(r.oid, c.oid, 'TRUNCATE')");

    /** 표를 지우는 것은 권한이 아니라 소유다. 표 소유 롤이나 스키마 소유 롤에 속하면 지울 수 있다 */
    private static final String DROP_TABLE = """
            SELECT n.nspname || '.' || c.relname
            """ + USER_TABLES + """
               AND c.relkind IN ('r', 'p', 'f')
               AND (pg_catalog.pg_has_role(current_user, c.relowner, 'MEMBER') OR pg_catalog.pg_has_role(current_user, n.nspowner, 'MEMBER'))
             ORDER BY 1 LIMIT 1
            """;

    private static final String DROP_DATABASE = """
            SELECT datname FROM pg_catalog.pg_database
             WHERE datname = pg_catalog.current_database() AND pg_catalog.pg_has_role(current_user, datdba, 'MEMBER')
            """;

    private PostgresMistakePrivileges() {
    }

    /** String.formatted를 쓰지 않는다. LIKE 패턴의 %가 서식 지정자로 읽혀 클래스 초기화가 깨졌다(IT에서 확인) */
    private static String reachableRole(String relation, String privilege) {
        return REACHABLE_ROLE.replace("{relation}", relation).replace("{privilege}", privilege);
    }

    /**
     * 대상 DB나 롤에 설정된 search_path를 따르면 거기 심은 같은 이름의 함수·연산자가 판정을 바꾼다.
     * SET LOCAL이라 트랜잭션이 끝나면 원래 값으로 돌아간다. autocommit을 끈 트랜잭션의 첫 문장으로 불러야 한다.
     */
    static void pinSearchPath(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(TIMEOUT_SECONDS);
            st.execute("SET LOCAL search_path = pg_catalog, pg_temp");
        }
    }

    static MistakePrivileges read(Connection c) throws SQLException {
        pinSearchPath(c);
        String account;
        boolean superuser;
        try (PreparedStatement ps = c.prepareStatement(IDENTITY)) {
            ps.setQueryTimeout(TIMEOUT_SECONDS);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                account = rs.getString("account");
                superuser = rs.getBoolean("superuser");
            }
        }
        Map<MistakeKind, Capability> byKind = new EnumMap<>(MistakeKind.class);
        if (superuser) {
            for (MistakeKind kind : MistakeKind.values()) {
                byKind.put(kind, new Capability(Answer.YES, "슈퍼유저이거나 슈퍼유저 롤로 전환할 수 있습니다"));
            }
            return new MistakePrivileges(account, byKind);
        }
        byKind.put(MistakeKind.UPDATE_DELETE, probe(c, UPDATE_DELETE,
                "UPDATE 또는 DELETE 권한: ", "UPDATE·DELETE 권한이 있는 표가 없습니다"));
        byKind.put(MistakeKind.TRUNCATE, probe(c, TRUNCATE,
                "TRUNCATE 권한: ", "TRUNCATE 권한이 있는 표가 없습니다"));
        byKind.put(MistakeKind.DROP_TABLE, probe(c, DROP_TABLE,
                "표 또는 스키마 소유: ", "소유한 표나 스키마가 없습니다"));
        byKind.put(MistakeKind.DROP_DATABASE, probe(c, DROP_DATABASE,
                "데이터베이스 소유: ", "데이터베이스 소유자가 아닙니다"));
        return new MistakePrivileges(account, byKind);
    }

    private static Capability probe(Connection c, String sql, String found, String none) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setQueryTimeout(TIMEOUT_SECONDS);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new Capability(Answer.YES, found + rs.getString(1))
                        : new Capability(Answer.NO, none);
            }
        }
    }
}
