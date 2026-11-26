package com.processing.authorization.repositories;

import com.processing.authorization.entities.LimitUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=update")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class LimitUsageRepositoryIT {

    private static final LocalDate DATE = LocalDate.of(2026, 11, 5);

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private LimitUsageRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private TransactionTemplate tx;
    private String pan;

    @BeforeEach
    void cleanDatabase() {
        tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> jdbc.execute("TRUNCATE limit_usage RESTART IDENTITY CASCADE"));
        pan = "400000%010d".formatted(ThreadLocalRandom.current().nextLong(10_000_000_000L));
    }

    @Test
    void firstUpsertCreatesUsage() {
        int updated = upsert(DATE, 300, 1_000, 3_000);

        assertThat(updated).isEqualTo(1);
        assertUsage(onlyUsage(), DATE, 300, 300);
    }

    @Test
    void secondUpsertAddsToSameRowWithoutDuplicatingIt() {
        assertThat(upsert(DATE, 300, 1_000, 3_000)).isEqualTo(1);
        LimitUsage original = onlyUsage();

        int updated = upsert(DATE, 200, 1_000, 3_000);

        LimitUsage after = onlyUsage();
        assertThat(updated).isEqualTo(1);
        assertThat(after.getId()).isEqualTo(original.getId());
        assertUsage(after, DATE, 500, 500);
    }

    @Test
    void acceptsExactDailyLimitAndRejectsNextUnit() {
        assertThat(upsert(DATE, 800, 1_000, 3_000)).isEqualTo(1);

        assertThat(upsert(DATE, 200, 1_000, 3_000)).isEqualTo(1);
        int updated = upsert(DATE, 1, 1_000, 3_000);

        assertThat(updated).isZero();
        assertUsage(onlyUsage(), DATE, 1_000, 1_000);
    }

    @Test
    void refusesFirstInsertWhenAmountExceedsDailyLimit() {
        int updated = upsert(DATE, 1_001, 1_000, 3_000);

        assertThat(updated).isZero();
        assertThat(rows()).isEmpty();
    }

    @Test
    void carriesMonthlyTotalToNextDay() {
        assertThat(upsert(DATE, 900, 1_000, 1_200)).isEqualTo(1);
        LocalDate nextDay = DATE.plusDays(1);

        assertThat(upsert(nextDay, 300, 1_000, 1_200)).isEqualTo(1);
        int updated = upsert(nextDay, 1, 1_000, 1_200);

        assertThat(updated).isZero();
        assertThat(rows().stream().sorted(Comparator.comparing(LimitUsage::getUsageDate)).toList())
                .satisfiesExactly(row -> assertUsage(row, DATE, 900, 900),
                        row -> assertUsage(row, nextDay, 300, 1_200));
    }

    private int upsert(LocalDate date, int amount, int daily, int monthly) {
        return tx.execute(status -> repository.upsertLimitUsage(
                pan, date, BigDecimal.valueOf(amount), BigDecimal.valueOf(daily), BigDecimal.valueOf(monthly)));
    }

    private List<LimitUsage> rows() {
        return tx.execute(status -> repository.findAll());
    }

    private LimitUsage onlyUsage() {
        List<LimitUsage> usages = rows();
        assertThat(usages).hasSize(1);
        return usages.getFirst();
    }

    private void assertUsage(LimitUsage usage, LocalDate date, int daily, int monthly) {
        assertThat(usage.getPan()).isEqualTo(pan);
        assertThat(usage.getUsageDate()).isEqualTo(date);
        assertThat(usage.getDailyAmount()).isEqualByComparingTo(BigDecimal.valueOf(daily));
        assertThat(usage.getMonthlyAmount()).isEqualByComparingTo(BigDecimal.valueOf(monthly));
    }
}
