package com.irion.irion_backend.domain.aiConsultation.comparison.repository;

import com.irion.irion_backend.domain.aiConsultation.comparison.entity.ComparisonConsultation;
import com.irion.irion_backend.global.config.TestcontainersConfig;
import jakarta.persistence.EntityManager;
import org.hibernate.StaleStateException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.concurrent.*;
import java.util.function.Supplier;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Import(TestcontainersConfig.class)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Sql("/sql/comparison-consultation-race.sql")
@Sql(scripts = "/sql/comparison-consultation-race-cleanup.sql",
        executionPhase = Sql.ExecutionPhase.AFTER_TEST_METHOD)
public class DirtyCheckingSaveRaceTest {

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

    @Autowired
    private EntityManager em;   // tx.execute 안에서 쓰면 그 스레드의 트랜잭션에 묶인다

    @Test
    @DisplayName("[비교] 변경 감지 방식은 읽은 사이 행이 삭제되면 커밋 시 예외가 난다.")
    void dirtyChecking_afterDeleteCommitted_throws() throws Exception {
        // given
        CountDownLatch readDone = new CountDownLatch(1);
        CountDownLatch deleteDone = new CountDownLatch(1);

        // when
        // T1
        Future<Integer> saveFuture = runInTx(() -> {
            ComparisonConsultation consultation = em.find(ComparisonConsultation.class, RACE_ID);
            readDone.countDown();;
            awaitLatch(deleteDone);

            ReflectionTestUtils.setField(consultation, "saved", true);
            return 1;
        });

        // T2
        Future<Integer> deleteFuture = runInTx(() -> {
            awaitLatch(readDone);
            return repository.deleteExpired(DELETE_NOW);
        });

        await(deleteFuture);
        deleteDone.countDown();

        // then
        assertThatThrownBy(() -> await(saveFuture))
                .isInstanceOf(ExecutionException.class)
                .rootCause()
                .isInstanceOf(StaleStateException.class);
        assertThat(await(deleteFuture)).isPositive();
        assertThat(exists()).isFalse();
    }
}
