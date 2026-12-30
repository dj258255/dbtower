package io.dbtower.e2e;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import io.dbtower.backup.internal.domain.BackupRun;
import io.dbtower.backup.internal.persistence.BackupRunRepository;
import io.dbtower.registry.DatabaseInstance;
import io.dbtower.registry.DatabaseInstanceRepository;
import io.dbtower.registry.DbmsType;
import io.dbtower.security.internal.domain.PlatformUser;
import io.dbtower.security.internal.persistence.PlatformUserRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static com.microsoft.playwright.assertions.PlaywrightAssertions.setDefaultAssertionTimeout;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 되돌리기 판정 카드. 대상 DB 없이 돈다 — 닿지 않는 PostgreSQL은 "알 수 없음"으로, 다른 기종은 "지원하지 않음"으로 보여야 한다.
 */
@EnabledIfEnvironmentVariable(named = "DBTOWER_E2E", matches = "1")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RecoverabilityE2ETest {

    private static final String PASSWORD = "e2e-recover-pass-1234";
    private static final String OPERATOR = "e2e-recover-operator";

    private static Playwright playwright;
    private static Browser browser;

    @LocalServerPort
    int port;
    @Autowired
    PlatformUserRepository users;
    @Autowired
    PasswordEncoder encoder;
    @Autowired
    DatabaseInstanceRepository instances;
    @Autowired
    BackupRunRepository runs;

    @TempDir
    Path dir;

    private final List<BrowserContext> contexts = new ArrayList<>();
    private final List<DatabaseInstance> seeded = new ArrayList<>();

    @BeforeAll
    static void launchBrowser() {
        // 대상 조회는 동시 2개로 줄을 선다(app.js targetApi). 닿지 않는 대상은 연결 제한 시간을 기다린다
        setDefaultAssertionTimeout(60_000);
        playwright = Playwright.create();
        browser = playwright.chromium().launch();
    }

    @AfterAll
    static void closeBrowser() {
        browser.close();
        playwright.close();
    }

    @AfterEach
    void cleanup() {
        contexts.forEach(BrowserContext::close);
        contexts.clear();
        runs.deleteAll();
        seeded.forEach(instances::delete);
        seeded.clear();
        users.findByUsername(OPERATOR).ifPresent(users::delete);
    }

    @Test
    void 닿지_않는_PostgreSQL은_권한을_알_수_없음으로_내고_덤프만_있으면_설정_기록만이라고_적는다() throws IOException {
        DatabaseInstance instance = seed(DbmsType.POSTGRESQL);
        Path dump = Files.writeString(dir.resolve("dump.sql"), "x");
        BackupRun run = new BackupRun(instance.getId(), LocalDateTime.now().minusHours(2), 10,
                BackupRun.Status.SUCCESS, "ok", dump.toString());
        run.setBackupType("FULL");
        runs.save(run);

        Page page = open(instance, 1512);
        page.click("#btn-recover");

        var row = page.locator("#recover-table tr[data-kind='DROP_TABLE']");
        assertThat(row).containsText("알 수 없음");
        assertThat(row).containsText("지난 시점까지만");
        assertThat(row).containsText("설정·기록만");
        assertThat(row.locator(".bk-SUCCESS")).hasCount(0);
        assertThat(page.locator("#recover-table tbody tr")).hasCount(4);
        row.locator("summary").click();
        screenshot(page, "recover-postgres.png");
    }

    @Test
    void 지원하지_않는_기종은_그렇게_적고_좁은_화면에서도_페이지가_넘치지_않는다() {
        Page page = open(seed(DbmsType.MYSQL), 390);
        page.click("#btn-recover");

        assertThat(page.locator("#recover-note")).containsText("지원하지 않습니다");
        assertThat(page.locator("#recover-table tr[data-kind='TRUNCATE']")).containsText("지원하지 않음");
        assertThat((Boolean) page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")).isTrue();
        screenshot(page, "recover-unsupported-narrow.png");
    }

    private DatabaseInstance seed(DbmsType type) {
        users.findByUsername(OPERATOR).orElseGet(() -> users.save(
                new PlatformUser(OPERATOR, encoder.encode(PASSWORD), PlatformUser.Role.OPERATOR)));
        DatabaseInstance instance = instances.save(new DatabaseInstance("e2e-recover-" + type, type,
                "127.0.0.1", 1, "sample", "u", "p"));
        seeded.add(instance);
        return instance;
    }

    private Page open(DatabaseInstance instance, int width) {
        BrowserContext context = browser.newContext(new Browser.NewContextOptions()
                .setTimezoneId("Asia/Seoul").setViewportSize(width, 900));
        context.setDefaultTimeout(30_000);
        contexts.add(context);
        String base = "http://localhost:" + port;
        Page page = context.newPage();
        page.navigate(base + "/login.html");
        page.fill("#username", OPERATOR);
        page.fill("#password", PASSWORD);
        page.click("button[type=submit]");
        page.waitForURL(Pattern.compile("^(?!.*/login).*$"));
        page.navigate(base + "/?instance=" + instance.getId());
        page.locator(".tab[data-tab='monitor']").click();
        page.locator(".mon-tab[data-mon='backup']").click();
        return page;
    }

    private void screenshot(Page page, String name) {
        page.locator(".recover-card").scrollIntoViewIfNeeded();
        page.locator(".recover-card").screenshot(
                new com.microsoft.playwright.Locator.ScreenshotOptions().setPath(Path.of("build/e2e", name)));
    }
}
