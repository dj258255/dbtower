package io.dbtower.operator.internal;

import io.dbtower.operator.ConnectionPools;
import io.dbtower.operator.VaultCredentials;
import io.dbtower.operator.model.MistakeKind;
import io.dbtower.operator.model.MistakePrivileges;
import io.dbtower.operator.model.MistakePrivileges.Answer;
import io.dbtower.operator.model.RecoveryServerFacts;
import io.dbtower.registry.ConsoleCredential;
import io.dbtower.registry.CredentialPurpose;
import io.dbtower.registry.DatabaseInstance;
import io.dbtower.registry.DbmsType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 권한 판정 SQL을 실제 PostgreSQL에 돌린다. 대역으로는 롤 상속·소유·스키마 USAGE를 확인할 수 없다.
 *
 * <p>{@code DBTOWER_PG_IT=1 ./gradlew test --tests '*PostgresRecoverabilityIT'} (포트는 DBTOWER_PG_IT_PORT, 기본 15432)
 */
@EnabledIfEnvironmentVariable(named = "DBTOWER_PG_IT", matches = "1")
class PostgresRecoverabilityIT {

    private static final String PASSWORD = "dbtower1234";
    private static final int PORT = Integer.parseInt(System.getenv().getOrDefault("DBTOWER_PG_IT_PORT", "15432"));
    private static final String DB = "recover_it";
    private static final String[] ROLES = {"rec_reader", "rec_updater", "rec_column", "rec_truncater", "rec_noinherit",
            "rec_noschema", "rec_viewer", "rec_table_owner", "rec_db_owner"};

    private static final ConnectionPools pools = new ConnectionPools(new VaultCredentials("", ""),
            15, 6, 5000, 600_000, 1_800_000, 30, 60_000);

    private static void run(String db, String... statements) throws SQLException {
        try (Connection c = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + PORT + "/" + db,
                "postgres", PASSWORD); Statement st = c.createStatement()) {
            for (String sql : statements) {
                st.execute(sql);
            }
        }
    }

    @BeforeAll
    static void seed() throws SQLException {
        cleanup();
        run("postgres", "CREATE DATABASE " + DB);
        for (String role : ROLES) {
            run("postgres", "CREATE ROLE " + role + " LOGIN PASSWORD '" + PASSWORD + "'");
        }
        run("postgres", "ALTER ROLE rec_noinherit NOINHERIT", "GRANT rec_updater TO rec_noinherit",
                "ALTER DATABASE " + DB + " OWNER TO rec_db_owner");
        run(DB, "CREATE SCHEMA app",
                "CREATE TABLE app.orders (id int, memo text)",
                "CREATE VIEW app.orders_view AS SELECT * FROM app.orders",
                "GRANT USAGE ON SCHEMA app TO rec_reader, rec_updater, rec_column, rec_truncater, rec_viewer, rec_table_owner",
                "GRANT SELECT ON app.orders TO rec_reader, rec_noschema",
                "GRANT UPDATE ON app.orders TO rec_updater, rec_noschema",
                "GRANT UPDATE (memo) ON app.orders TO rec_column",
                "GRANT TRUNCATE ON app.orders TO rec_truncater",
                "GRANT DELETE ON app.orders_view TO rec_viewer",
                "CREATE TABLE app.mine (id int)",
                "ALTER TABLE app.mine OWNER TO rec_table_owner");
    }

    @AfterAll
    static void cleanup() throws SQLException {
        pools.closeAll();
        run("postgres", "DROP DATABASE IF EXISTS " + DB + " WITH (FORCE)");
        for (String role : ROLES) {
            run("postgres", "DROP ROLE IF EXISTS " + role);
        }
    }

    private static PostgresOperator operator(String monitor) {
        DatabaseInstance instance = new DatabaseInstance("recover-it", DbmsType.POSTGRESQL, "127.0.0.1", PORT, DB,
                monitor, PASSWORD);
        ReflectionTestUtils.setField(instance, "id", 9300L + monitor.hashCode());
        return new PostgresOperator(instance, pools, null);
    }

    private static MistakePrivileges privileges(String role) {
        return operator("rec_reader").mistakePrivileges(CredentialPurpose.WRITE, new ConsoleCredential(role, PASSWORD));
    }

    private static void expect(MistakePrivileges p, Answer update, Answer truncate, Answer dropTable, Answer dropDb) {
        assertThat(p.of(MistakeKind.UPDATE_DELETE).answer()).as("%s UPDATE/DELETE", p.account()).isEqualTo(update);
        assertThat(p.of(MistakeKind.TRUNCATE).answer()).as("%s TRUNCATE", p.account()).isEqualTo(truncate);
        assertThat(p.of(MistakeKind.DROP_TABLE).answer()).as("%s DROP TABLE", p.account()).isEqualTo(dropTable);
        assertThat(p.of(MistakeKind.DROP_DATABASE).answer()).as("%s DROP DATABASE", p.account()).isEqualTo(dropDb);
    }

    @Test
    void 모니터_계정과_읽기_계정은_아무_실수도_낼_수_없다() {
        MistakePrivileges monitor = operator("rec_reader").mistakePrivileges(null, null);
        assertThat(monitor.account()).isEqualTo("rec_reader");
        expect(monitor, Answer.NO, Answer.NO, Answer.NO, Answer.NO);
    }

    @Test
    void 표_권한_열_권한_뷰_권한_NOINHERIT_롤까지_본다() {
        expect(privileges("rec_updater"), Answer.YES, Answer.NO, Answer.NO, Answer.NO);
        expect(privileges("rec_column"), Answer.YES, Answer.NO, Answer.NO, Answer.NO);
        expect(privileges("rec_viewer"), Answer.YES, Answer.NO, Answer.NO, Answer.NO);
        expect(privileges("rec_noinherit"), Answer.YES, Answer.NO, Answer.NO, Answer.NO);
        expect(privileges("rec_truncater"), Answer.NO, Answer.YES, Answer.NO, Answer.NO);
    }

    @Test
    void 스키마_USAGE가_없으면_표_권한만으로는_낼_수_없다() {
        expect(privileges("rec_noschema"), Answer.NO, Answer.NO, Answer.NO, Answer.NO);
    }

    @Test
    void 표_DROP은_소유로_DB_DROP은_데이터베이스_소유로_판단한다() {
        expect(privileges("rec_table_owner"), Answer.YES, Answer.YES, Answer.YES, Answer.NO);
        expect(privileges("rec_db_owner"), Answer.NO, Answer.NO, Answer.NO, Answer.YES);
        expect(privileges("postgres"), Answer.YES, Answer.YES, Answer.YES, Answer.YES);
    }

    /** 대상 DB가 같은 서명의 함수를 search_path 앞에 두어도 판정이 뒤집히면 안 된다 */
    @Test
    void search_path에_심은_가짜_함수는_판정을_바꾸지_못한다() throws SQLException {
        run(DB, "CREATE SCHEMA evil",
                "CREATE FUNCTION evil.pg_has_role(name, oid, text) RETURNS boolean LANGUAGE sql AS 'SELECT false'",
                "GRANT USAGE ON SCHEMA evil TO rec_table_owner",
                "ALTER ROLE rec_table_owner SET search_path = evil, pg_catalog");
        pools.closeAll();
        try {
            expect(privileges("rec_table_owner"), Answer.YES, Answer.YES, Answer.YES, Answer.NO);
        } finally {
            run("postgres", "ALTER ROLE rec_table_owner RESET search_path");
            run(DB, "DROP SCHEMA evil CASCADE");
        }
    }

    @Test
    void 고정한_search_path는_트랜잭션이_끝나면_연결에_남지_않는다() throws SQLException {
        try (Connection c = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + PORT + "/" + DB,
                "postgres", PASSWORD); Statement st = c.createStatement()) {
            st.execute("SET search_path = app, public");
            c.setAutoCommit(false);
            PostgresMistakePrivileges.read(c);
            assertThat(searchPath(st)).isEqualTo("pg_catalog, pg_temp");
            c.rollback();
            assertThat(searchPath(st)).isEqualTo("app, public");
        }
    }

    private static String searchPath(Statement st) throws SQLException {
        try (ResultSet rs = st.executeQuery("SHOW search_path")) {
            rs.next();
            return rs.getString(1);
        }
    }

    @Test
    void 접속하지_못한_계정은_알_수_없음이다() {
        MistakePrivileges p = operator("rec_reader").mistakePrivileges(CredentialPurpose.READ,
                new ConsoleCredential("rec_nobody", "wrong"));
        expect(p, Answer.UNKNOWN, Answer.UNKNOWN, Answer.UNKNOWN, Answer.UNKNOWN);
    }

    @Test
    void 권한이_없는_모니터_계정으로도_wal_level과_archive_mode를_읽는다() throws SQLException {
        RecoveryServerFacts facts = operator("rec_reader").recoveryServerFacts().orElseThrow();
        assertThat(facts.walLevel()).isIn("minimal", "replica", "logical");
        assertThat(facts.archiveMode()).isIn("off", "on", "always");
        assertThat(facts.serverArchiving()).isNotNull();
        assertThat(facts.managedService()).isNull();
    }
}
