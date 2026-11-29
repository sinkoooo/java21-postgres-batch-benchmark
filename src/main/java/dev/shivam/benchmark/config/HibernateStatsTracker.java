package dev.shivam.benchmark.config;

import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.springframework.stereotype.Component;

import java.util.function.Supplier;

@Component
public class HibernateStatsTracker {

    private final Statistics statistics;

    public HibernateStatsTracker(EntityManagerFactory emf) {
        SessionFactory sf = emf.unwrap(SessionFactory.class);
        this.statistics = sf.getStatistics();
        this.statistics.setStatisticsEnabled(true);
    }

    public <T> TrackedResult<T> trackSqlCount(Supplier<T> operation) {
        long before = statistics.getPrepareStatementCount();
        long startNanos = System.nanoTime();
        T result = operation.get();
        long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;
        long executed = Math.max(0L, statistics.getPrepareStatementCount() - before);
        return new TrackedResult<>(result, elapsedMillis, executed);
    }

    public record TrackedResult<T>(T value, long elapsedMillis, long sqlStatements) {
    }
}
