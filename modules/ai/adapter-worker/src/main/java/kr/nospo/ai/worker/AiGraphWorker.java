package kr.nospo.ai.worker;

import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;

import kr.nospo.ai.application.AiGraphStore;
import kr.nospo.ai.application.AiGraphs;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class AiGraphWorker {
    private final AiGraphStore store;
    private final AiGraphs graphs;
    private final Clock clock;
    private final Semaphore workers = new Semaphore(2);

    AiGraphWorker(AiGraphStore store, AiGraphs graphs, Clock clock) {
        this.store = store;
        this.graphs = graphs;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${nospo.ai.poll-ms:1000}")
    void poll() {
        for (var expired : store.expiredAnalysis(clock.instant())) graphs.finish(expired, Map.of());
        if (workers.availablePermits() == 0) return;
        for (var job : store.queued()) {
            if (!workers.tryAcquire()) break;
            Thread.startVirtualThread(() -> {
                try {
                    process(job);
                } finally {
                    workers.release();
                }
            });
        }
    }

    private void process(UUID job) {
        try {
            if (!store.startAnalysis(job)) return;
            Map<UUID, String> quotes = Map.of();
            try {
                quotes = graphs.analyze(job);
            } finally {
                graphs.finish(job, quotes);
            }
        } catch (RuntimeException error) {
            LoggerFactory.getLogger(AiGraphWorker.class).warn("AI graph job {} could not be processed ({})",
                    job, error.getClass().getSimpleName());
        }
    }
}
