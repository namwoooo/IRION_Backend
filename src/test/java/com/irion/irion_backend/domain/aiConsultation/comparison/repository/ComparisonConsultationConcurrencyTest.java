package com.irion.irion_backend.domain.aiConsultation.comparison.repository;

import com.irion.irion_backend.domain.aiConsultation.common.enums.ConsultationStatus;
import com.irion.irion_backend.domain.aiConsultation.comparison.entity.ComparisonConsultation;
import com.irion.irion_backend.global.config.TestcontainersConfig;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Import(TestcontainersConfig.class)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Sql("/sql/comparison-consultation-race.sql")
@Sql(scripts = "/sql/comparison-consultation-race-cleanup.sql",
    executionPhase = Sql.ExecutionPhase.AFTER_TEST_METHOD)
class ComparisonConsultationConcurrencyTest {

    @Autowired
    private ComparisonConsultationRepository repository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private TransactionTemplate tx;
    private ExecutorService executor;

    private static final Long OWNER_ID = 9101L;
    private static final Long RACE_ID = 9101L;
    private static final long TIMEOUT_SEC = 5;

    private static final LocalDateTime EXPIRES_AT = LocalDateTime.of(2030, 1, 1, 12, 0);
    private static final LocalDateTime SAVE_NOW = EXPIRES_AT.minusNanos(1_000);
    private static final LocalDateTime DELETE_NOW = EXPIRES_AT;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        executor = Executors.newFixedThreadPool(2);
    }

    @AfterEach
    void tearDown() {
        executor.shutdown();
    }

    // -- helper -- //

    private <T> Future<T> runInTx(Supplier<T> work) {
        return executor.submit(() -> tx.execute(status -> work.get()));
    }

    private <T> T await(Future<T> future) throws Exception {
        return future.get(TIMEOUT_SEC, SECONDS);
    }

    private void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(TIMEOUT_SEC, SECONDS)) {
                throw new IllegalStateException("latch 대기 시간 초과");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private boolean exists() {
        return repository.findById(RACE_ID).isPresent();
    }

    private boolean isSaved() {
        return repository.findById(RACE_ID)
                .map(ComparisonConsultation::isSaved)
                .orElse(false);
    }

    // --- A. 순서를 고정한 재현 --- //

    @Test
    @DisplayName("저장하려고 읽은 사이에 만료 삭제가 커밋되면, 저장은 예외 없이 0행이다.")
    void save_afterDeleteCommitted_returnsZeroWithoutException() throws Exception{
        // given
        CountDownLatch readDone = new CountDownLatch(1);
        CountDownLatch deleteDone = new CountDownLatch(1);

        // when
        // T1
        Future<Integer> saveFuture = runInTx(() -> {
            repository.findOwnedById(RACE_ID, OWNER_ID).orElseThrow();
            readDone.countDown();
            awaitLatch(deleteDone);
            return repository.updateSaved(RACE_ID, SAVE_NOW, ConsultationStatus.COMPLETED);
        });

        // T2
        Future<Integer> deleteFuture = runInTx(() -> {
            awaitLatch(readDone);
            return repository.deleteExpired(DELETE_NOW);
        });

        await(deleteFuture);
        deleteDone.countDown();

        // then
        assertThat(await(saveFuture)).isZero();
        assertThat(exists()).isFalse();
    }

    @Test
    @DisplayName("저장이 먼저 커밋되면, 만료 삭제는 저장된 컨설팅을 지우지 않는다.")
    void delete_afterSaveCommitted_keepsSavedRow() {
        // given & when
        tx.execute(status -> repository.updateSaved(RACE_ID, SAVE_NOW, ConsultationStatus.COMPLETED));
        tx.execute(status -> repository.deleteExpired(DELETE_NOW));

        // then
        assertThat(exists() && isSaved()).isTrue();
    }

    // ----- B. 동시 저장 2건 ----- //

    @Test
    @DisplayName("같은 컨설팅을 동시에 두 번 저장해도 한 건만 반영된다.")
    void concurrentSaves_onlyOneUpdates() throws Exception {
        // given
        CountDownLatch start = new CountDownLatch(1);

        // when
        Future<Integer> first = runInTx(() -> {
            awaitLatch(start);
            return repository.updateSaved(RACE_ID, SAVE_NOW, ConsultationStatus.COMPLETED);
        });
        Future<Integer> second = runInTx(() -> {
            awaitLatch(start);
            return repository.updateSaved(RACE_ID, SAVE_NOW, ConsultationStatus.COMPLETED);
        });
        start.countDown();

        // then
        assertThat(await(first) + await(second)).isEqualTo(1);
        assertThat(isSaved()).isTrue();
    }

    // ----- C. 무작위 경쟁 ----- //
    private static final AtomicInteger saveWins = new AtomicInteger();
    private static final AtomicInteger deleteWins = new AtomicInteger();

    @RepeatedTest(100)  // 반복마다 시드와 정리 SQL이 다시 실행됨
    @DisplayName("저장과 만료 삭제가 동시에 실행되면 항상 한쪽만 성공한다.")
    void saveAndDelete_race_onlyOneWins() throws Exception {
        // given
        CountDownLatch start = new CountDownLatch(1);

        // when
        Future<Integer> saveFuture = runInTx(() -> {
            awaitLatch(start);
            return repository.updateSaved(RACE_ID, SAVE_NOW, ConsultationStatus.COMPLETED);
        });
        Future<Integer> deleteFuture = runInTx(() -> {
            awaitLatch(start);
            return repository.deleteExpired(DELETE_NOW);
        });
        start.countDown();

        awaitLatch(start);

        boolean saved = await(saveFuture) == 1;
        await(deleteFuture);
        boolean deleted = !exists();

        // then
        assertThat(saved && deleted).isFalse();
        assertThat(saved || deleted).isTrue();
        if (saved) {
            assertThat(isSaved()).isTrue();
        }

        if (saved) saveWins.incrementAndGet();
        if (deleted) deleteWins.incrementAndGet();
    }

    @AfterAll
    static void printRaceResult() {
        System.out.println("saveWins: " + saveWins);
        System.out.println("deleteWins: " + deleteWins);
    }
}
