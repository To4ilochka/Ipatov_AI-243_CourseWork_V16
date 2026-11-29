package ua.op.edu.ipatov.volunteer.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import ua.op.edu.ipatov.volunteer.domain.*;
import ua.op.edu.ipatov.volunteer.dto.ApiDtos.*;
import ua.op.edu.ipatov.volunteer.exception.AccessPolicyViolationException;
import ua.op.edu.ipatov.volunteer.exception.DomainConflictException;
import ua.op.edu.ipatov.volunteer.exception.ResourceNotFoundException;
import ua.op.edu.ipatov.volunteer.repository.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Розширені модульні тести шару підсумкових звітів (ExecutionReport і методи звітування у WorkflowCoordinationService):
 * перевірка переходів статусів, граничних умов, прав доступу, повторного подання та верифікації координатором.
 */
@ExtendWith(MockitoExtension.class)
class ExecutionReportWorkflowUnitTest {

    @Mock
    private UserAccountRepository userRepository;
    @Mock
    private VolunteerTaskRepository taskRepository;
    @Mock
    private TaskApplicationRepository applicationRepository;
    @Mock
    private ExecutionReportRepository reportRepository;
    @Mock
    private AuditEventRepository auditRepository;
    @Mock
    private SkillMatchRecommendationService recommendationService;

    private WorkflowCoordinationService workflowService;

    private UserAccount ownerCoord;
    private UserAccount foreignCoord;
    private UserAccount volA;
    private UserAccount volB;
    private Initiative activeInit;
    private VolunteerTask singleSeatTask;
    private VolunteerTask multiSeatTask;
    private TaskApplication approvedApp;

    @BeforeEach
    void setUp() {
        workflowService = new WorkflowCoordinationService(
                userRepository, taskRepository, applicationRepository,
                reportRepository, auditRepository, recommendationService, new ContactVisibilityPolicy());

        ownerCoord = user(1L, "coord1@test.ua", UserRole.COORDINATOR);
        foreignCoord = user(2L, "coord2@test.ua", UserRole.COORDINATOR);
        volA = user(10L, "volA@test.ua", UserRole.VOLUNTEER);
        volB = user(11L, "volB@test.ua", UserRole.VOLUNTEER);

        activeInit = new Initiative(ownerCoord, "Цифрова інклюзія Одеси", "Освіта та ІТ", "Одеса",
                "Навчальна ініціатива підвищення вебдоступності муніципальних ресурсів",
                InitiativeStatus.ACTIVE, LocalDate.now().minusDays(2), LocalDate.now().plusDays(25));
        setId(activeInit, 50L);

        singleSeatTask = new VolunteerTask(activeInit, "Аудит форми реєстрації",
                "Детальна перевірка доступності форм для екранних дикторів",
                "Одеса, онлайн", WorkFormat.REMOTE, TaskUrgency.HIGH, 1,
                new BigDecimal("4.0"), Instant.now().plus(5, ChronoUnit.DAYS));
        setId(singleSeatTask, 70L);
        singleSeatTask.incrementApprovedCount(); // approvedCount=1 == maxVolunteers=1 -> IN_PROGRESS

        multiSeatTask = new VolunteerTask(activeInit, "Командне сортування гуманітарного набору",
                "Організація комплектування та обліку наборів першої необхідності",
                "Одеса, склад №2", WorkFormat.ONSITE, TaskUrgency.NORMAL, 3,
                new BigDecimal("5.0"), Instant.now().plus(7, ChronoUnit.DAYS));
        setId(multiSeatTask, 71L);
        multiSeatTask.incrementApprovedCount(); // approvedCount=1 < maxVolunteers=3 -> OPEN

        approvedApp = new TaskApplication(singleSeatTask, volA,
                "Маю досвід проведення WCAG-аудиту та тестування NVDA.", new BigDecimal("94.5"));
        setId(approvedApp, 300L);
        approvedApp.approve(ownerCoord, "Призначено до виконання", Instant.now().minus(1, ChronoUnit.HOURS));
    }

    @Test
    @DisplayName("Доменна сутність ExecutionReport: життєвий цикл SUBMITTED -> NEEDS_REVISION -> SUBMITTED -> VERIFIED із забороною редагування")
    void domainEntityEnforcesReportLifecycleTransitions() {
        ExecutionReport report = new ExecutionReport(approvedApp, volA,
                "Початковий опис виконаних робіт достатньої довжини.", new BigDecimal("3.5"), "Перевірено 4 екрани");
        assertThat(report.getStatus()).isEqualTo(ReportStatus.SUBMITTED);
        assertThat(report.getVerifiedAt()).isNull();
        assertThat(report.getVersion()).isEqualTo(0L);

        Instant t1 = Instant.now();
        report.requestRevision("Уточніть перелік перевірених сторінок і час роботи", t1);
        assertThat(report.getStatus()).isEqualTo(ReportStatus.NEEDS_REVISION);
        assertThat(report.getCoordinatorFeedback()).contains("Уточніть перелік");
        assertThat(report.getUpdatedAt()).isEqualTo(t1);
        assertThat(report.getVerifiedAt()).isNull();

        Instant t2 = t1.plusSeconds(60);
        report.updateByAuthor("Оновлений детальний звіт із переліком усіх 6 перевірених сторінок.",
                new BigDecimal("4.5"), "6 екранів, 12 зауважень", t2);
        assertThat(report.getStatus()).isEqualTo(ReportStatus.SUBMITTED);
        assertThat(report.getHoursSpent()).isEqualByComparingTo("4.5");
        assertThat(report.getImpactMetrics()).isEqualTo("6 екранів, 12 зауважень");
        assertThat(report.getUpdatedAt()).isEqualTo(t2);

        Instant t3 = t2.plusSeconds(120);
        report.verify("Прийнято в повному обсязі", t3);
        assertThat(report.getStatus()).isEqualTo(ReportStatus.VERIFIED);
        assertThat(report.getVerifiedAt()).isEqualTo(t3);

        assertThatThrownBy(() -> report.updateByAuthor("Спроба змінити після верифікації",
                new BigDecimal("5.0"), null, t3.plusSeconds(30)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Підтверджений звіт");
    }

    @Test
    @DisplayName("Подання й повторне оновлення звіту через submitOrUpdateReport: створення, доопрацювання без дубліката та відмова після VERIFIED")
    void submitOrUpdateReportCreatesUpdatesAndBlocksVerified() {
        when(userRepository.findById(10L)).thenReturn(Optional.of(volA));
        when(applicationRepository.findDetailedById(300L)).thenReturn(Optional.of(approvedApp));
        when(reportRepository.findByApplicationId(300L)).thenReturn(Optional.empty());
        when(reportRepository.save(any(ExecutionReport.class))).thenAnswer(inv -> {
            ExecutionReport r = inv.getArgument(0);
            if (r.getId() == null) {
                setId(r, 601L);
            }
            return r;
        });

        // 1. Первинне подання звіту
        ReportDto created = workflowService.submitOrUpdateReport(10L, new SubmitReportRequest(
                300L, "  Виконано базовий аудит форми реєстрації та складено таблицю помилок.  ",
                new BigDecimal("3.0"), "  4 екрани  "));
        assertThat(created.id()).isEqualTo(601L);
        assertThat(created.status()).isEqualTo(ReportStatus.SUBMITTED);
        assertThat(created.summary()).isEqualTo("Виконано базовий аудит форми реєстрації та складено таблицю помилок.");
        assertThat(created.impactMetrics()).isEqualTo("4 екрани");

        // 2. Повернення координатором на доопрацювання та повторне подання тим самим автором
        ExecutionReport existing = new ExecutionReport(approvedApp, volA,
                created.summary(), created.hoursSpent(), created.impactMetrics());
        setId(existing, 601L);
        existing.requestRevision("Додайте посилання на чек-лист WCAG", Instant.now());
        when(reportRepository.findByApplicationId(300L)).thenReturn(Optional.of(existing));

        ReportDto resubmitted = workflowService.submitOrUpdateReport(10L, new SubmitReportRequest(
                300L, "Оновлено звіт після зауважень координатора з повним переліком критеріїв.",
                new BigDecimal("4.5"), null));
        assertThat(resubmitted.id()).isEqualTo(601L);
        assertThat(resubmitted.status()).isEqualTo(ReportStatus.SUBMITTED);
        assertThat(resubmitted.hoursSpent()).isEqualByComparingTo("4.5");
        assertThat(resubmitted.impactMetrics()).isNull();

        // 3. Після фінальної верифікації повторне подання повертає REPORT_ALREADY_VERIFIED
        existing.verify("Звіт підтверджено", Instant.now());
        assertThatThrownBy(() -> workflowService.submitOrUpdateReport(10L, new SubmitReportRequest(
                300L, "Спроба повторно надіслати вже підтверджений звіт.",
                new BigDecimal("5.0"), "Додатково")))
                .isInstanceOf(DomainConflictException.class)
                .extracting("errorCode").isEqualTo("REPORT_ALREADY_VERIFIED");

        verify(auditRepository, times(2)).save(any(AuditEvent.class));
    }

    @Test
    @DisplayName("Блокування подання звіту для непогоджених заявок (PENDING/REJECTED/CANCELLED), чужої заявки та відсутніх сутностей")
    void submitReportRejectsNonApprovedForeignAndMissingEntities() {
        when(userRepository.findById(999L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> workflowService.submitOrUpdateReport(999L,
                new SubmitReportRequest(300L, "Текст звіту достатньої довжини понад 20 символів.", new BigDecimal("2.0"), null)))
                .isInstanceOf(ResourceNotFoundException.class);

        when(userRepository.findById(10L)).thenReturn(Optional.of(volA));
        when(applicationRepository.findDetailedById(999L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> workflowService.submitOrUpdateReport(10L,
                new SubmitReportRequest(999L, "Текст звіту достатньої довжини понад 20 символів.", new BigDecimal("2.0"), null)))
                .isInstanceOf(ResourceNotFoundException.class);

        // Чужа заявка (volB намагається подати звіт за заявкою volA)
        when(userRepository.findById(11L)).thenReturn(Optional.of(volB));
        when(applicationRepository.findDetailedById(300L)).thenReturn(Optional.of(approvedApp));
        assertThatThrownBy(() -> workflowService.submitOrUpdateReport(11L,
                new SubmitReportRequest(300L, "Спроба подати звіт за чужою заявкою волонтера.", new BigDecimal("2.0"), null)))
                .isInstanceOf(AccessPolicyViolationException.class);

        // Заявка у статусі PENDING
        TaskApplication pendingApp = new TaskApplication(multiSeatTask, volA, "Мотивація волонтера", new BigDecimal("80.0"));
        setId(pendingApp, 301L);
        when(applicationRepository.findDetailedById(301L)).thenReturn(Optional.of(pendingApp));
        assertThatThrownBy(() -> workflowService.submitOrUpdateReport(10L,
                new SubmitReportRequest(301L, "Спроба подати звіт до погодження заявки.", new BigDecimal("2.0"), null)))
                .isInstanceOf(DomainConflictException.class)
                .extracting("errorCode").isEqualTo("APPLICATION_NOT_APPROVED");

        // Заявка у статусі REJECTED
        TaskApplication rejectedApp = new TaskApplication(multiSeatTask, volA, "Мотивація волонтера", new BigDecimal("80.0"));
        setId(rejectedApp, 302L);
        rejectedApp.reject(ownerCoord, "Недостатньо досвіду для цього етапу", Instant.now());
        when(applicationRepository.findDetailedById(302L)).thenReturn(Optional.of(rejectedApp));
        assertThatThrownBy(() -> workflowService.submitOrUpdateReport(10L,
                new SubmitReportRequest(302L, "Спроба подати звіт за відхиленою заявкою.", new BigDecimal("2.0"), null)))
                .isInstanceOf(DomainConflictException.class)
                .extracting("errorCode").isEqualTo("APPLICATION_NOT_APPROVED");

        // Заявка у статусі CANCELLED
        TaskApplication cancelledApp = new TaskApplication(multiSeatTask, volA, "Мотивація волонтера", new BigDecimal("80.0"));
        setId(cancelledApp, 303L);
        cancelledApp.cancelByVolunteer(Instant.now());
        when(applicationRepository.findDetailedById(303L)).thenReturn(Optional.of(cancelledApp));
        assertThatThrownBy(() -> workflowService.submitOrUpdateReport(10L,
                new SubmitReportRequest(303L, "Спроба подати звіт за скасованою заявкою.", new BigDecimal("2.0"), null)))
                .isInstanceOf(DomainConflictException.class)
                .extracting("errorCode").isEqualTo("APPLICATION_NOT_APPROVED");
    }

    @Test
    @DisplayName("Заборона скасування погодженої заявки після подання підсумкового звіту (REPORT_ALREADY_SUBMITTED)")
    void cancelApplicationBlockedWhenReportAlreadyExists() {
        ExecutionReport report = new ExecutionReport(approvedApp, volA,
                "Звіт уже подано на перевірку координатору.", new BigDecimal("4.0"), null);
        setId(report, 610L);

        when(userRepository.findById(10L)).thenReturn(Optional.of(volA));
        when(applicationRepository.findDetailedById(300L)).thenReturn(Optional.of(approvedApp));
        when(reportRepository.findByApplicationId(300L)).thenReturn(Optional.of(report));

        assertThatThrownBy(() -> workflowService.cancelApplicationByVolunteer(10L, 300L))
                .isInstanceOf(DomainConflictException.class)
                .extracting("errorCode").isEqualTo("REPORT_ALREADY_SUBMITTED");
    }

    @Test
    @DisplayName("Редагування звіту за ID (updateExistingReportById): успіх після NEEDS_REVISION та 404 для неіснуючого ID")
    void updateExistingReportByIdHandlesRevisionAndMissingReport() {
        when(reportRepository.findDetailedById(999L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> workflowService.updateExistingReportById(10L, 999L,
                new SubmitReportRequest(300L, "Оновлення неіснуючого звіту за ID.", new BigDecimal("2.0"), null)))
                .isInstanceOf(ResourceNotFoundException.class);

        ExecutionReport report = new ExecutionReport(approvedApp, volA,
                "Первинний варіант звіту для доопрацювання.", new BigDecimal("3.0"), null);
        setId(report, 620L);
        report.requestRevision("Доповніть показники результату", Instant.now());

        when(reportRepository.findDetailedById(620L)).thenReturn(Optional.of(report));
        when(reportRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        ReportDto updated = workflowService.updateExistingReportById(10L, 620L,
                new SubmitReportRequest(300L, "  Виправлений звіт із доданими кількісними показниками. ",
                        new BigDecimal("4.0"), "  Перевірено 10 компонентів  "));

        assertThat(updated.status()).isEqualTo(ReportStatus.SUBMITTED);
        assertThat(updated.summary()).isEqualTo("Виправлений звіт із доданими кількісними показниками.");
        assertThat(updated.impactMetrics()).isEqualTo("Перевірено 10 компонентів");
        verify(auditRepository).save(any(AuditEvent.class));
    }

    @Test
    @DisplayName("Перевірка звіту координатором: повернення на доопрацювання, верифікація з автозавершенням заповненого завдання і збереження OPEN при вільних місцях")
    void coordinatorReviewHandlesRevisionAutoCompleteAndPartialSeats() {
        ExecutionReport fullTaskReport = new ExecutionReport(approvedApp, volA,
                "Виконано аудит форми реєстрації в повному обсязі.", new BigDecimal("4.0"), "100% чек-листа");
        setId(fullTaskReport, 630L);

        when(userRepository.findById(1L)).thenReturn(Optional.of(ownerCoord));
        when(reportRepository.findDetailedById(630L)).thenReturn(Optional.of(fullTaskReport));
        when(reportRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        // 1. Повернення на доопрацювання НЕ завершує завдання
        ReportDto rev = workflowService.reviewReportByCoordinator(1L, 630L,
                new VerifyReportRequest(ReportStatus.NEEDS_REVISION, "Додайте скріншот протоколу NVDA"));
        assertThat(rev.status()).isEqualTo(ReportStatus.NEEDS_REVISION);
        assertThat(rev.coordinatorFeedback()).isEqualTo("Додайте скріншот протоколу NVDA");
        assertThat(singleSeatTask.getStatus()).isEqualTo(TaskStatus.IN_PROGRESS);

        // 2. Повторна подача автором та фінальна верифікація -> автозавершення singleSeatTask (1/1 місць)
        fullTaskReport.updateByAuthor("Додано скріншот протоколу NVDA і підсумковий перелік виправлень.",
                new BigDecimal("4.5"), "Протокол додано", Instant.now());
        ReportDto verified = workflowService.reviewReportByCoordinator(1L, 630L,
                new VerifyReportRequest(ReportStatus.VERIFIED, "Перевірено, роботу прийнято"));
        assertThat(verified.status()).isEqualTo(ReportStatus.VERIFIED);
        assertThat(verified.verifiedAt()).isNotNull();
        assertThat(singleSeatTask.getStatus()).isEqualTo(TaskStatus.COMPLETED);
        verify(taskRepository).save(singleSeatTask);

        // 3. Верифікація звіту для завдання з вільними місцями (1/3) залишає завдання OPEN
        TaskApplication partialApp = new TaskApplication(multiSeatTask, volA, "Мотивація на сортування", new BigDecimal("88.0"));
        setId(partialApp, 310L);
        partialApp.approve(ownerCoord, "Ок", Instant.now());
        ExecutionReport partialReport = new ExecutionReport(partialApp, volA,
                "Сортування першої партії гуманітарних наборів завершено.", new BigDecimal("5.0"), "30 наборів");
        setId(partialReport, 631L);
        when(reportRepository.findDetailedById(631L)).thenReturn(Optional.of(partialReport));

        ReportDto partialVerified = workflowService.reviewReportByCoordinator(1L, 631L,
                new VerifyReportRequest(ReportStatus.VERIFIED, "Першу зміну підтверджено"));
        assertThat(partialVerified.status()).isEqualTo(ReportStatus.VERIFIED);
        assertThat(multiSeatTask.getStatus()).isEqualTo(TaskStatus.OPEN);
    }

    @Test
    @DisplayName("Негативні перевірки верифікації звіту: чужий координатор (403), волонтер (403), SUBMITTED (409), повторна верифікація (409), короткий коментар (409), 404")
    void coordinatorReviewEnforcesAccessAndStateGuards() {
        ExecutionReport report = new ExecutionReport(approvedApp, volA,
                "Звіт про виконання завдання на перевірку.", new BigDecimal("4.0"), null);
        setId(report, 640L);

        // Роль VOLUNTEER не має права викликати reviewReportByCoordinator
        when(userRepository.findById(10L)).thenReturn(Optional.of(volA));
        assertThatThrownBy(() -> workflowService.reviewReportByCoordinator(10L, 640L,
                new VerifyReportRequest(ReportStatus.VERIFIED, "Самоперевірка заборонена")))
                .isInstanceOf(AccessPolicyViolationException.class);

        // Чужий координатор (іншої ініціативи) отримує 403
        when(userRepository.findById(2L)).thenReturn(Optional.of(foreignCoord));
        when(reportRepository.findDetailedById(640L)).thenReturn(Optional.of(report));
        assertThatThrownBy(() -> workflowService.reviewReportByCoordinator(2L, 640L,
                new VerifyReportRequest(ReportStatus.VERIFIED, "Спроба перевірити чужу ініціативу")))
                .isInstanceOf(AccessPolicyViolationException.class);

        // Неіснуючий звіт -> 404
        when(userRepository.findById(1L)).thenReturn(Optional.of(ownerCoord));
        when(reportRepository.findDetailedById(999L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> workflowService.reviewReportByCoordinator(1L, 999L,
                new VerifyReportRequest(ReportStatus.VERIFIED, "Перевірка неіснуючого звіту")))
                .isInstanceOf(ResourceNotFoundException.class);

        // Некоректний цільовий статус SUBMITTED -> 409 INVALID_REPORT_TRANSITION
        assertThatThrownBy(() -> workflowService.reviewReportByCoordinator(1L, 640L,
                new VerifyReportRequest(ReportStatus.SUBMITTED, "Недозволений статус переходу")))
                .isInstanceOf(DomainConflictException.class)
                .extracting("errorCode").isEqualTo("INVALID_REPORT_TRANSITION");

        // Занадто короткий або порожній коментар -> 409 FEEDBACK_REQUIRED
        assertThatThrownBy(() -> workflowService.reviewReportByCoordinator(1L, 640L,
                new VerifyReportRequest(ReportStatus.VERIFIED, "  ок  ")))
                .isInstanceOf(DomainConflictException.class)
                .extracting("errorCode").isEqualTo("FEEDBACK_REQUIRED");

        // Повторна перевірка вже підтвердженого звіту -> 409 REPORT_ALREADY_VERIFIED
        report.verify("Прийнято першим рішенням", Instant.now());
        assertThatThrownBy(() -> workflowService.reviewReportByCoordinator(1L, 640L,
                new VerifyReportRequest(ReportStatus.NEEDS_REVISION, "Спроба скасувати верифікацію")))
                .isInstanceOf(DomainConflictException.class)
                .extracting("errorCode").isEqualTo("REPORT_ALREADY_VERIFIED");
    }

    @Test
    @DisplayName("Перегляд переліків звітів волонтера та координатора з перевіркою ролі координатора")
    void listReportsReturnsDtosAndEnforcesCoordinatorRole() {
        ExecutionReport report = new ExecutionReport(approvedApp, volA,
                "Звіт для перевірки переліків кабінетів.", new BigDecimal("4.0"), "20 годин");
        setId(report, 650L);

        when(reportRepository.findByAuthorIdOrderBySubmittedAtDesc(10L)).thenReturn(List.of(report));
        List<ReportDto> volReports = workflowService.listVolunteerReports(10L);
        assertThat(volReports).hasSize(1);
        assertThat(volReports.get(0).authorId()).isEqualTo(10L);

        when(userRepository.findById(1L)).thenReturn(Optional.of(ownerCoord));
        when(reportRepository.findAllForCoordinator(1L)).thenReturn(List.of(report));
        List<ReportDto> coordReports = workflowService.listCoordinatorReports(1L);
        assertThat(coordReports).hasSize(1);
        assertThat(coordReports.get(0).taskId()).isEqualTo(70L);

        when(userRepository.findById(10L)).thenReturn(Optional.of(volA));
        assertThatThrownBy(() -> workflowService.listCoordinatorReports(10L))
                .isInstanceOf(AccessPolicyViolationException.class);
    }

    private static UserAccount user(Long id, String email, UserRole role) {
        UserAccount u = new UserAccount(email, "hash", "Тестовий " + id, role,
                "Одеса", "+380501234567", "@tg" + id, null);
        setId(u, id);
        return u;
    }

    private static void setId(Object entity, Long id) {
        try {
            var f = entity.getClass().getDeclaredField("id");
            f.setAccessible(true);
            f.set(entity, id);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }
}
