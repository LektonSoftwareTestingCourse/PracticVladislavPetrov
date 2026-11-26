package com.processing.cardmanagement.repositories;

import com.processing.cardmanagement.exceptions.PanCollisionException;
import com.processing.cardmanagement.mappers.CardExpiryDateMapper;
import com.processing.cardmanagement.mappers.CardPersistenceMapperImpl;
import com.processing.cardmanagement.models.Card;
import com.processing.cardmanagement.models.CardStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=validate")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({CardRepositoryPersistenceAdapter.class, CardPersistenceMapperImpl.class, CardExpiryDateMapper.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class CardRepositoryIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private CardRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private TransactionTemplate tx;

    @BeforeEach
    void cleanDatabase() {
        tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> jdbc.execute("TRUNCATE cards RESTART IDENTITY CASCADE"));
    }

    @Test
    void createsAndReadsCardInSeparateTransactions() {
        Card card = card();

        tx.executeWithoutResult(status -> repository.create(card));

        Card found = tx.execute(status -> repository.findByPan(card.pan()).orElseThrow());
        assertThat(found).isEqualTo(card);
    }

    @Test
    void rejectsSecondActiveCardWithSamePan() {
        Card card = card();
        tx.executeWithoutResult(status -> repository.create(card));
        Card duplicate = card.copyWithPan(card.pan());

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> repository.create(duplicate)))
                .isInstanceOf(PanCollisionException.class);

        Card found = tx.execute(status -> repository.findByPan(card.pan()).orElseThrow());
        assertThat(found).isEqualTo(card);
    }

    @Test
    void reusesPanAfterSoftDelete() {
        Card original = card();
        tx.executeWithoutResult(status -> {
            repository.create(original);
            repository.update(original.deleted());
        });
        Card replacement = original.copyWithPan(original.pan());

        tx.executeWithoutResult(status -> repository.create(replacement));

        assertThat(tx.execute(status -> repository.findByPan(original.pan()).orElseThrow()).id())
                .isEqualTo(replacement.id());
        assertThat(jdbc.queryForList("SELECT status FROM cards WHERE pan = ?", String.class, original.pan()))
                .containsExactlyInAnyOrder("ACTIVE", "DELETED");
    }

    @Test
    void appliesAllFlywayMigrationsOnEmptyPostgres() {
        assertThat(jdbc.queryForList("""
                SELECT version FROM flyway_schema_history
                WHERE success AND version IS NOT NULL
                ORDER BY installed_rank
                """, String.class))
                .containsExactly("5.1", "5.2", "5.3", "5.4", "5.5", "5.6", "5.7", "5.8");
        assertThat(jdbc.queryForObject("""
                SELECT indexdef FROM pg_indexes
                WHERE schemaname = current_schema() AND indexname = 'uk_cards_pan'
                """, String.class))
                .contains("UNIQUE INDEX", "WHERE", "DELETED");
    }

    private Card card() {
        String pan = "400000%010d".formatted(ThreadLocalRandom.current().nextLong(10_000_000_000L));
        return new Card(UUID.randomUUID(), pan, "400000", "TEST HOLDER",
                YearMonth.of(2032, 9), CardStatus.ACTIVE, "643",
                BigDecimal.valueOf(20_000), BigDecimal.valueOf(60_000), BigDecimal.valueOf(17_000),
                "ISS001", Instant.parse("2026-01-03T12:00:00Z"));
    }
}
