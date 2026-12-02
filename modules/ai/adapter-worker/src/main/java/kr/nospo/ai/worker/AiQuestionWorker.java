package kr.nospo.ai.worker;

import kr.nospo.ai.application.AiQuestionStore;
import kr.nospo.ai.application.AiQuestionStore.Question;
import kr.nospo.ai.application.AiQuestions;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

@Component
class AiQuestionWorker {
    private static final int MAX_ANSWER_CHARS = 12_000;
    private static final int MAX_PROVIDER_CHUNKS = 4_999;
    private static final int DELTA_BATCH_CHARS = 256;
    private static final long DELTA_BATCH_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    private final AiQuestions questions;
    private final AiQuestionStore store;
    private final Semaphore workers = new Semaphore(2);

    AiQuestionWorker(AiQuestions questions, AiQuestionStore store) {
        this.questions = questions;
        this.store = store;
    }

    @Scheduled(fixedDelayString = "${nospo.ai.poll-ms:1000}")
    void poll() {
        var now = questions.now();
        for (UUID id : store.expired(now)) questions.finish(id, null, null, "JOB_TIMEOUT");
        if (workers.availablePermits() == 0) return;
        for (UUID id : store.queued(now)) {
            if (!workers.tryAcquire()) break;
            Thread.startVirtualThread(() -> {
                try {
                    process(id);
                } finally {
                    workers.release();
                }
            });
        }
    }

    void process(UUID id) {
        var question = questions.begin(id);
        if (question == null) return;
        var output = new AnswerOutput(question);
        try {
            questions.generate(question, output::accept);
            String answer = output.answer.toString();
            if (answer.isBlank()) throw new IllegalStateException("Empty AI answer");
            output.flush();
            questions.finish(id, answer, questions.citations(question, answer), null);
        } catch (Exception error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            LoggerFactory.getLogger(AiQuestionWorker.class).warn(
                    "AI job {} failed ({})", question.job(), error.getClass().getSimpleName());
            questions.finish(id, null, null, "AI_GENERATION_FAILED");
        }
    }

    private final class AnswerOutput {
        private final Question question;
        private final StringBuilder answer = new StringBuilder();
        private int chunks;
        private int sequence = 1;
        private int sentChars;
        private long lastFlush;

        private AnswerOutput(Question question) {
            this.question = question;
        }

        private void accept(String delta) {
            if (delta.length() > MAX_ANSWER_CHARS - answer.length() || ++chunks > MAX_PROVIDER_CHUNKS)
                throw new IllegalStateException("AI answer exceeds the output limit");
            answer.append(delta);
            if (sequence == 1 || answer.length() - sentChars >= DELTA_BATCH_CHARS
                    || System.nanoTime() - lastFlush >= DELTA_BATCH_NANOS) {
                flush();
            }
        }

        private void flush() {
            if (sentChars == answer.length()) return;
            questions.append(question, ++sequence, answer.substring(sentChars));
            sentChars = answer.length();
            lastFlush = System.nanoTime();
        }
    }

    @Scheduled(fixedDelay = 3600000L)
    void prune() {
        store.pruneDeltas(questions.now().minus(1, ChronoUnit.DAYS));
    }
}
