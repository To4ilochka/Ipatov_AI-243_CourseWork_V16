package ua.op.edu.ipatov.volunteer.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import ua.op.edu.ipatov.volunteer.domain.*;
import ua.op.edu.ipatov.volunteer.dto.ApiDtos.*;
import ua.op.edu.ipatov.volunteer.repository.*;
import ua.op.edu.ipatov.volunteer.security.PlatformUserDetails;
import ua.op.edu.ipatov.volunteer.service.WorkflowCoordinationService;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Інтеграційні тести шару підсумкових звітів (REST API + Thymeleaf MVC + PostgreSQL 16):
 * життєвий цикл подання, доопрацювання, верифікації, гранична валідація полів та контроль прав доступу.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ExecutionReportIntegrationTest {

    private static final String PASS = "ReportTest#2026!Secure15";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private UserAccountRepository userRepository;
    @Autowired private SkillRepository skillRepository;
    @Autowired private InitiativeRepository initiativeRepository;
    @Autowired private VolunteerTaskRepository taskRepository;
    @Autowired private TaskApplicationRepository applicationRepository;
    @Autowired private ExecutionReportRepository reportRepository;
    @Autowired private AuditEventRepository auditRepository;
    @Autowired private WorkflowCoordinationService workflowService;

    private UserAccount coord1;
    private UserAccount coord2;
    private UserAccount vol1;
    private UserAccount vol2;
    private VolunteerTask singleSeatTask;
    private VolunteerTask openTwoSeatTask;

    @BeforeEach
    void seedReportScenario() {
        reportRepository.deleteAll();
        applicationRepository.deleteAll();
        taskRepository.deleteAll();
        initiativeRepository.deleteAll();
        auditRepository.deleteAll();
        userRepository.deleteAll();
        skillRepository.deleteAll();

        Skill skill = skillRepository.save(new Skill("REP_TEST_SK", "Координація звітності", "Організація"));
        String hash = passwordEncoder.encode(PASS);

        coord1 = userRepository.save(new UserAccount("rep.c1@test.op.edu.ua", hash, "Координатор Одеси",
                UserRole.COORDINATOR, "Одеса", "+380501111111", "@repc1", null));
        coord2 = userRepository.save(new UserAccount("rep.c2@test.op.edu.ua", hash, "Координатор Львова",
                UserRole.COORDINATOR, "Львів", "+380502222222", "@repc2", null));

        vol1 = new UserAccount("rep.v1@test.op.edu.ua", hash, "Волонтер Автор",
                UserRole.VOLUNTEER, "Одеса", "+380931111111", "@repv1", null);
        vol1.getSkills().add(new VolunteerSkill(vol1, skill, (short) 3, null));
        vol1 = userRepository.save(vol1);

        vol2 = new UserAccount("rep.v2@test.op.edu.ua", hash, "Волонтер Сторонній",
                UserRole.VOLUNTEER, "Одеса", "+380932222222", "@repv2", null);
        vol2.getSkills().add(new VolunteerSkill(vol2, skill, (short) 2, null));
        vol2 = userRepository.save(vol2);

        Initiative init1 = initiativeRepository.save(new Initiative(coord1, "Ініціатива контролю якості",
                "Організація", "Одеса", "Навчальна ініціатива для інтеграційної перевірки життєвого циклу звітів.",
                InitiativeStatus.ACTIVE, LocalDate.now().minusDays(2), LocalDate.now().plusDays(30)));

        singleSeatTask = new VolunteerTask(init1, "Індивідуальне завдання з верифікацією",
                "Завдання з одним місцем для перевірки автозавершення після верифікації звіту.",
                "м. Одеса", WorkFormat.ONSITE, TaskUrgency.HIGH, 1,
                new BigDecimal("4.0"), Instant.now().plus(5, ChronoUnit.DAYS));
        singleSeatTask.getRequiredSkills().add(new TaskRequiredSkill(singleSeatTask, skill, (short) 2, true, (short) 5));
        singleSeatTask = taskRepository.save(singleSeatTask);

        openTwoSeatTask = new VolunteerTask(init1, "Командне завдання на два місця",
                "Завдання для перевірки подання звіту без передчасного закриття набору учасників.",
                "м. Одеса", WorkFormat.HYBRID, TaskUrgency.NORMAL, 2,
                new BigDecimal("3.0"), Instant.now().plus(8, ChronoUnit.DAYS));
        openTwoSeatTask = taskRepository.save(openTwoSeatTask);
    }

    @Test
    @DisplayName("REST-цикл звіту: подання -> повторне оновлення без дубліката -> NEEDS_REVISION -> PUT -> VERIFIED -> блокування повторних змін (409)")
    void restReportRevisionVerificationAndImmutabilityFlow() throws Exception {
        ApplicationDto app = workflowService.submitApplication(vol1.getId(),
                new SubmitApplicationRequest(singleSeatTask.getId(), "Готовий виконати повний обсяг робіт і подати звіт."));
        workflowService.approveApplication(coord1.getId(), app.id(), "Погоджено на завдання");

        // 1. Первинна подача звіту -> 201 Created
        String rep1Json = mockMvc.perform(post("/api/volunteer/reports")
                        .with(httpBasic("rep.v1@test.op.edu.ua", PASS))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new SubmitReportRequest(
                                app.id(), "Перша редакція підсумкового звіту про виконання робіт.",
                                new BigDecimal("3.5"), "Опрацьовано 5 анкет"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("SUBMITTED"))
                .andReturn().getResponse().getContentAsString();
        Long reportId = objectMapper.readTree(rep1Json).get("id").asLong();

        // 2. Повторний POST до верифікації оновлює існуючий запис без створення дубліката у БД
        mockMvc.perform(post("/api/volunteer/reports")
                        .with(httpBasic("rep.v1@test.op.edu.ua", PASS))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new SubmitReportRequest(
                                app.id(), "Уточнена редакція підсумкового звіту перед перевіркою.",
                                new BigDecimal("4.0"), "Опрацьовано 7 анкет"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(reportId))
                .andExpect(jsonPath("$.hoursSpent").value(4.0));
        assertThat(reportRepository.count()).isEqualTo(1);

        // 3. Скасування заявки після подання звіту заборонено -> 409 REPORT_ALREADY_SUBMITTED
        mockMvc.perform(post("/api/volunteer/applications/{id}/cancel", app.id())
                        .with(httpBasic("rep.v1@test.op.edu.ua", PASS)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REPORT_ALREADY_SUBMITTED"));

        // 4. Координатор повертає звіт на доопрацювання (NEEDS_REVISION)
        mockMvc.perform(post("/api/coordinator/reports/{id}/review", reportId)
                        .with(httpBasic("rep.c1@test.op.edu.ua", PASS))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new VerifyReportRequest(
                                ReportStatus.NEEDS_REVISION, "Додайте підсумок витрачених матеріалів"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NEEDS_REVISION"))
                .andExpect(jsonPath("$.coordinatorFeedback").value("Додайте підсумок витрачених матеріалів"));

        // 5. Автор виправляє звіт через PUT -> статус повертається у SUBMITTED
        mockMvc.perform(put("/api/volunteer/reports/{reportId}", reportId)
                        .with(httpBasic("rep.v1@test.op.edu.ua", PASS))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new SubmitReportRequest(
                                app.id(), "Доповнений звіт із детальним переліком використаних матеріалів.",
                                new BigDecimal("4.5"), "Опрацьовано 7 анкет, 2 комплекти матеріалів"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUBMITTED"));

        // 6. Координатор підтверджує звіт (VERIFIED) -> завдання з 1/1 місць автоматично переходить у COMPLETED
        mockMvc.perform(post("/api/coordinator/reports/{id}/review", reportId)
                        .with(httpBasic("rep.c1@test.op.edu.ua", PASS))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new VerifyReportRequest(
                                ReportStatus.VERIFIED, "Звіт перевірено та затверджено"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("VERIFIED"))
                .andExpect(jsonPath("$.verifiedAt").isNotEmpty());

        VolunteerTask refreshedTask = taskRepository.findById(singleSeatTask.getId()).orElseThrow();
        assertThat(refreshedTask.getStatus()).isEqualTo(TaskStatus.COMPLETED);

        // 7. Подальші спроби редагування автором або повторного рев'ю координатором -> 409 REPORT_ALREADY_VERIFIED
        mockMvc.perform(put("/api/volunteer/reports/{reportId}", reportId)
                        .with(httpBasic("rep.v1@test.op.edu.ua", PASS))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new SubmitReportRequest(
                                app.id(), "Спроба змінити вже верифікований звіт через PUT.",
                                new BigDecimal("6.0"), null))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REPORT_ALREADY_VERIFIED"));

        mockMvc.perform(post("/api/coordinator/reports/{id}/review", reportId)
                        .with(httpBasic("rep.c1@test.op.edu.ua", PASS))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new VerifyReportRequest(
                                ReportStatus.NEEDS_REVISION, "Повторна зміна після верифікації"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REPORT_ALREADY_VERIFIED"));
    }

    @Test
    @DisplayName("REST негативні та граничні сценарії звітів: PENDING-заявка (409), чужа заявка/координатор (403), межі годин і тексту (400), 404")
    void restReportValidationAccessAndBoundaryChecks() throws Exception {
        ApplicationDto pendingApp = workflowService.submitApplication(vol1.getId(),
                new SubmitApplicationRequest(openTwoSeatTask.getId(), "Заявка, яка ще перебуває на розгляді координатора."));

        // 1. Подача звіту за непогодженою заявкою (PENDING) -> 409 APPLICATION_NOT_APPROVED
        mockMvc.perform(post("/api/volunteer/reports")
                        .with(httpBasic("rep.v1@test.op.edu.ua", PASS))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new SubmitReportRequest(
                                pendingApp.id(), "Спроба подати звіт до затвердження заявки координатором.",
                                new BigDecimal("2.0"), null))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("APPLICATION_NOT_APPROVED"));

        // 2. Граничні помилки Bean Validation (години < 0.5, години > 200, текст < 20 симв.) -> 400 VALIDATION_ERROR
        mockMvc.perform(post("/api/volunteer/reports")
                        .with(httpBasic("rep.v1@test.op.edu.ua", PASS))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new SubmitReportRequest(
                                pendingApp.id(), "Закоротко", new BigDecimal("0.2"), null))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors.summary").exists())
                .andExpect(jsonPath("$.fieldErrors.hoursSpent").exists());

        mockMvc.perform(post("/api/volunteer/reports")
                        .with(httpBasic("rep.v1@test.op.edu.ua", PASS))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new SubmitReportRequest(
                                pendingApp.id(), "Текст достатньої довжини для перевірки верхньої межі годин.",
                                new BigDecimal("205.0"), null))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.hoursSpent").exists());

        // Погоджуємо заявку vol1 і перевіряємо права доступу сторонніх
        workflowService.approveApplication(coord1.getId(), pendingApp.id(), "Призначено до участі");

        // 3. Волонтер 2 намагається подати звіт за погодженою заявкою Волонтера 1 -> 403 ACCESS_POLICY_VIOLATION
        mockMvc.perform(post("/api/volunteer/reports")
                        .with(httpBasic("rep.v2@test.op.edu.ua", PASS))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new SubmitReportRequest(
                                pendingApp.id(), "Сторонній волонтер намагається подати звіт за чужою заявкою.",
                                new BigDecimal("2.0"), null))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCESS_POLICY_VIOLATION"));

        ReportDto rep = workflowService.submitOrUpdateReport(vol1.getId(), new SubmitReportRequest(
                pendingApp.id(), "Коректний звіт Волонтера 1 для перевірки прав координаторів.",
                new BigDecimal("3.0"), "Виконано вчасно"));

        // 4. Чужий координатор (coord2) не може перевіряти звіт ініціативи coord1 -> 403
        mockMvc.perform(post("/api/coordinator/reports/{id}/review", rep.id())
                        .with(httpBasic("rep.c2@test.op.edu.ua", PASS))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new VerifyReportRequest(
                                ReportStatus.VERIFIED, "Спроба чужого координатора підтвердити звіт"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCESS_POLICY_VIOLATION"));

        // 5. Волонтер не має доступу до координаторського маршруту рев'ю -> 403
        mockMvc.perform(post("/api/coordinator/reports/{id}/review", rep.id())
                        .with(httpBasic("rep.v1@test.op.edu.ua", PASS))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new VerifyReportRequest(
                                ReportStatus.VERIFIED, "Самопідтвердження волонтером"))))
                .andExpect(status().isForbidden());

        // 6. Недопустимий статус переходу (SUBMITTED) -> 409 INVALID_REPORT_TRANSITION
        mockMvc.perform(post("/api/coordinator/reports/{id}/review", rep.id())
                        .with(httpBasic("rep.c1@test.op.edu.ua", PASS))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new VerifyReportRequest(
                                ReportStatus.SUBMITTED, "Спроба повернути статус SUBMITTED"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_REPORT_TRANSITION"));

        // 7. Неіснуючий ідентифікатор звіту -> 404 NOT_FOUND
        mockMvc.perform(put("/api/volunteer/reports/{reportId}", 999999L)
                        .with(httpBasic("rep.v1@test.op.edu.ua", PASS))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new SubmitReportRequest(
                                pendingApp.id(), "Оновлення неіснуючого звіту в інтеграційному тесті.",
                                new BigDecimal("2.0"), null))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));

        mockMvc.perform(post("/api/coordinator/reports/{id}/review", 999999L)
                        .with(httpBasic("rep.c1@test.op.edu.ua", PASS))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new VerifyReportRequest(
                                ReportStatus.VERIFIED, "Перевірка неіснуючого звіту"))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    @DisplayName("MVC-форми звітів із CSRF: валідація полів (400), подання, блокування чужого координатора та повне підтвердження")
    void mvcReportSubmissionAndCoordinatorReviewFormsWork() throws Exception {
        ApplicationDto app = workflowService.submitApplication(vol1.getId(),
                new SubmitApplicationRequest(singleSeatTask.getId(), "Готовий виконати завдання через вебінтерфейс MVC."));
        workflowService.approveApplication(coord1.getId(), app.id(), "Погоджено");

        PlatformUserDetails vol1Principal = new PlatformUserDetails(vol1);
        PlatformUserDetails coord1Principal = new PlatformUserDetails(coord1);
        PlatformUserDetails coord2Principal = new PlatformUserDetails(coord2);

        // 1. Некоректні дані у вебформі звіту -> 400 Bad Request без редиректа (збереження форми)
        mockMvc.perform(post("/volunteer/reports")
                        .with(user(vol1Principal)).with(csrf())
                        .param("applicationId", app.id().toString())
                        .param("summary", "Коротко")
                        .param("hoursSpent", "0.1"))
                .andExpect(status().isBadRequest());
        assertThat(reportRepository.count()).isZero();

        // 2. Коректне подання звіту через вебформу -> 302 на кабінет волонтера
        mockMvc.perform(post("/volunteer/reports")
                        .with(user(vol1Principal)).with(csrf())
                        .param("applicationId", app.id().toString())
                        .param("summary", "Усі роботи виконано через вебінтерфейс, результати зафіксовано.")
                        .param("hoursSpent", "4.0")
                        .param("impactMetrics", "Завершено 100% чек-листа"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/volunteer/dashboard"))
                .andExpect(flash().attributeExists("successMessage"));

        ExecutionReport saved = reportRepository.findByApplicationId(app.id()).orElseThrow();
        assertThat(saved.getStatus()).isEqualTo(ReportStatus.SUBMITTED);

        // 3. Чужий координатор (coord2) через MVC-форму отримує flash errorMessage, статус у БД не змінюється
        mockMvc.perform(post("/coordinator/reports/{id}/review", saved.getId())
                        .with(user(coord2Principal)).with(csrf())
                        .param("targetStatus", "VERIFIED")
                        .param("feedback", "Спроба перевірити чужий звіт через форму"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/coordinator/dashboard"))
                .andExpect(flash().attributeExists("errorMessage"));
        assertThat(reportRepository.findById(saved.getId()).orElseThrow().getStatus()).isEqualTo(ReportStatus.SUBMITTED);

        // 4. Занадто короткий коментар власника-координатора відхиляється з flash errorMessage
        mockMvc.perform(post("/coordinator/reports/{id}/review", saved.getId())
                        .with(user(coord1Principal)).with(csrf())
                        .param("targetStatus", "VERIFIED")
                        .param("feedback", "ок"))
                .andExpect(status().is3xxRedirection())
                .andExpect(flash().attributeExists("errorMessage"));
        assertThat(reportRepository.findById(saved.getId()).orElseThrow().getStatus()).isEqualTo(ReportStatus.SUBMITTED);

        // 5. Коректна верифікація власником-координатором через MVC-форму -> VERIFIED + завдання COMPLETED
        mockMvc.perform(post("/coordinator/reports/{id}/review", saved.getId())
                        .with(user(coord1Principal)).with(csrf())
                        .param("targetStatus", "VERIFIED")
                        .param("feedback", "Роботу прийнято, години підтверджено"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/coordinator/dashboard"))
                .andExpect(flash().attributeExists("successMessage"));

        assertThat(reportRepository.findById(saved.getId()).orElseThrow().getStatus()).isEqualTo(ReportStatus.VERIFIED);
        assertThat(taskRepository.findById(singleSeatTask.getId()).orElseThrow().getStatus()).isEqualTo(TaskStatus.COMPLETED);
    }
}
