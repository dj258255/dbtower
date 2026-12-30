package io.dbtower.backup;

import io.dbtower.audit.internal.persistence.AuditEventRepository;
import io.dbtower.backup.internal.domain.BackupRun;
import io.dbtower.backup.internal.persistence.BackupRunRepository;
import io.dbtower.operator.DbmsOperator;
import io.dbtower.operator.DbmsOperatorFactory;
import io.dbtower.operator.model.LogChain;
import io.dbtower.operator.model.MistakeKind;
import io.dbtower.operator.model.MistakePrivileges;
import io.dbtower.operator.model.RecoveryServerFacts;
import io.dbtower.registry.CredentialPurpose;
import io.dbtower.registry.DatabaseInstance;
import io.dbtower.registry.DatabaseInstanceRepository;
import io.dbtower.registry.DbmsType;
import io.dbtower.registry.internal.domain.InstanceCredential;
import io.dbtower.registry.internal.persistence.InstanceCredentialRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 인가, 백업 이력·산출물에서 판정까지의 조립, 콘솔 계정 접속의 감사 기록. 대상 DB는 대역이다(SQL은 PostgresRecoverabilityIT) */
@SpringBootTest
@AutoConfigureMockMvc
class RecoverabilityApiIntegrationTest {

    @Autowired
    MockMvc mvc;
    @Autowired
    DatabaseInstanceRepository instances;
    @Autowired
    BackupRunRepository runs;
    @Autowired
    InstanceCredentialRepository credentials;
    @Autowired
    AuditEventRepository audits;

    @MockitoBean
    DbmsOperatorFactory factory;

    @TempDir
    Path dir;

    private DatabaseInstance instance;
    private DbmsOperator operator;

    @BeforeEach
    void seed() {
        audits.deleteAll();
        instance = instances.save(new DatabaseInstance("recover-api", DbmsType.POSTGRESQL, "127.0.0.1", 1,
                "sample", "monitor_user", "p"));
        operator = mock(DbmsOperator.class);
        when(factory.create(any())).thenReturn(operator);
        when(operator.recoveryServerFacts())
                .thenReturn(Optional.of(new RecoveryServerFacts("replica", "off", false, null)));
        when(operator.mistakePrivileges(isNull(), isNull()))
                .thenReturn(privileges("monitor_user", MistakePrivileges.Answer.NO));
        when(operator.logChain(any(), any())).thenReturn(new LogChain(LogChain.Status.CONTIGUOUS, "이어짐"));
    }

    @AfterEach
    void cleanup() {
        runs.deleteAll();
        credentials.deleteAll();
        instances.delete(instance);
    }

    private static MistakePrivileges privileges(String account, MistakePrivileges.Answer answer) {
        Map<MistakeKind, MistakePrivileges.Capability> all = new EnumMap<>(MistakeKind.class);
        for (MistakeKind kind : MistakeKind.values()) {
            all.put(kind, new MistakePrivileges.Capability(answer, "근거"));
        }
        return new MistakePrivileges(account, all);
    }

    private void backup(String type, int hoursAgo, boolean fileExists) throws IOException {
        Path file = dir.resolve(type + hoursAgo);
        if (fileExists) {
            Files.writeString(file, "x");
        }
        BackupRun run = new BackupRun(instance.getId(), LocalDateTime.now().minusHours(hoursAgo), 1000,
                BackupRun.Status.SUCCESS, "ok", file.toString());
        run.setBackupType(type);
        runs.save(run);
    }

    private String url() {
        return "/api/instances/" + instance.getId() + "/recoverability";
    }

    @Test
    @WithMockUser(roles = "VIEWER")
    void 관제_전용_계정은_볼_수_없다() throws Exception {
        mvc.perform(get(url())).andExpect(status().isForbidden());
    }

    /** Spring MVC는 HEAD를 GET 처리기로 넘긴다. 메서드를 GET으로 좁힌 규칙은 HEAD를 놓친다 */
    @Test
    @WithMockUser(roles = "VIEWER")
    void 관제_전용_계정은_HEAD로도_볼_수_없다() throws Exception {
        mvc.perform(head(url())).andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(roles = "APPROVER")
    void 승인자도_볼_수_없다() throws Exception {
        mvc.perform(get(url())).andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(roles = "OPERATOR")
    void 백업이_없으면_수단_없음이고_콘솔_계정이_없으면_감사_행도_없다() throws Exception {
        mvc.perform(get(url())).andExpect(status().isOk())
                .andExpect(jsonPath("$.mistakes.length()").value(4))
                .andExpect(jsonPath("$.mistakes[0].recovery").value("NONE"))
                .andExpect(jsonPath("$.mistakes[0].canHappen").value("NO"))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("monitor_user"))));
        assertThat(audits.findAll()).isEmpty();
    }

    @Test
    @WithMockUser(roles = "OPERATOR")
    void 물리_백업_뒤_WAL이_있으면_시점_복구이고_변경_계정은_감사에_남는다() throws Exception {
        credentials.save(new InstanceCredential(instance.getId(), CredentialPurpose.WRITE, "writer_user", "p"));
        when(operator.mistakePrivileges(eq(CredentialPurpose.WRITE), any()))
                .thenReturn(privileges("writer_user", MistakePrivileges.Answer.YES));
        backup("PHYSICAL", 10, true);
        backup("LOG", 1, true);

        mvc.perform(get(url())).andExpect(status().isOk())
                .andExpect(jsonPath("$.mistakes[0].recovery").value("POINT_IN_TIME"))
                .andExpect(jsonPath("$.mistakes[0].restoreCheck").value("NOT_TESTED"))
                .andExpect(jsonPath("$.mistakes[0].canHappen").value("YES"))
                .andExpect(jsonPath("$.mistakes[0].accounts[1].purpose").value("WRITE"));
        assertThat(audits.findAll()).singleElement()
                .satisfies(e -> assertThat(e.getAction()).contains("recoverability", "WRITE"));
    }

    @Test
    @WithMockUser(roles = "OPERATOR")
    void 물리_백업보다_앞선_WAL은_시점_복구_근거가_아니다() throws Exception {
        backup("LOG", 11, true);
        backup("PHYSICAL", 10, true);

        mvc.perform(get(url())).andExpect(jsonPath("$.mistakes[0].recovery").value("UNKNOWN"));
    }

    @Test
    @WithMockUser(roles = "OPERATOR")
    void 마지막_WAL_산출물이_없으면_그_시각까지라고_말하지_않는다() throws Exception {
        backup("PHYSICAL", 10, true);
        backup("LOG", 5, true);
        backup("LOG", 1, false);

        mvc.perform(get(url())).andExpect(jsonPath("$.mistakes[0].recovery").value("UNKNOWN"));
    }

    @Test
    @WithMockUser(roles = "OPERATOR")
    void 이력은_성공이어도_산출물이_없으면_알_수_없음이다() throws Exception {
        backup("FULL", 2, false);

        mvc.perform(get(url()))
                .andExpect(jsonPath("$.mistakes[0].recovery").value("UNKNOWN"))
                .andExpect(jsonPath("$.backups.lastLogicalAt").isNotEmpty());
    }

    @Test
    @WithMockUser(roles = "OPERATOR")
    void 지원하지_않는_기종은_그렇게_표시하고_계정_접속도_하지_않는다() throws Exception {
        when(operator.recoveryServerFacts()).thenReturn(Optional.empty());

        mvc.perform(get(url())).andExpect(status().isOk())
                .andExpect(jsonPath("$.supported").value(false))
                .andExpect(jsonPath("$.mistakes[0].recovery").value("UNSUPPORTED"))
                .andExpect(jsonPath("$.mistakes[0].canHappen").value("UNKNOWN"));
        org.mockito.Mockito.verify(operator, org.mockito.Mockito.never()).mistakePrivileges(any(), any());
    }
}
