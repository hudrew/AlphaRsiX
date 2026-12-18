package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static com.quant.alpharsix.server.service.DialogueResearchCard.bad;

@Slf4j
@Service
public final class DialogueResearchService {
    private static final String DATA_VERSION = "synthetic-xauusd-v1";
    private static final long TTL_MS = Duration.ofHours(2).toMillis();
    private static final int MAX_RUNS = 64;
    private final Map<UUID, Job> jobs = new HashMap<>();
    private final Map<RunKey, Job> byCard = new HashMap<>();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8), Thread.ofVirtual().name("dialogue-research-", 0).factory());

    private final Replay replay;

    public DialogueResearchService() {
        this((card, cancelled) -> DialogueTickReplay.replay(card, DialogueTickReplay.syntheticTicks(), cancelled));
    }

    DialogueResearchService(Replay replay) { this.replay = replay; }

    @FunctionalInterface
    interface Replay {
        DialogueTickReplay.Result evaluate(DialogueTickReplay.Card card, BooleanSupplier cancelled);
    }

    public record Capabilities(String dataVersion, String classification, boolean formalAvailable, String reason, boolean modelAvailable) {}
    public record Draft(DialogueTickReplay.Card card, List<String> needsReview, String source) {}
    public record Task(UUID id, State state, DialogueTickReplay.Card card, String dataVersion, String cardHash,
                       long createdAtUtcMs, DialogueTickReplay.Result result, String error) {}
    public enum State {
        QUEUED, RUNNING, COMPLETED, FAILED, CANCELLED;
        boolean terminal() { return this != QUEUED && this != RUNNING; }
    }

    public Capabilities capabilities(boolean modelAvailable) {
        return new Capabilities(DATA_VERSION, "SYNTHETIC", false,
                "仅能演示。未接入该模板的正式签名数据、成本复核及样本外证据；禁止导出策略。", modelAvailable);
    }

    public Draft draft(String question) {
        return DialogueResearchCard.draft(question);
    }

    public synchronized Task start(String sessionId, Object candidate, String version, boolean confirmed) {
        if (!confirmed || !DATA_VERSION.equals(version)) throw bad("须确认研究卡；仅支持内置演示数据版本");
        UUID session = requiredUuid(sessionId, "会话");
        DialogueTickReplay.Card card = DialogueResearchCard.parse(candidate);
        purgeExpired();
        RunKey key = new RunKey(session, cardHash(card));
        Job previous = byCard.get(key);
        if (previous != null) return previous.view();
        return enqueue(key, card);
    }

    private Task enqueue(RunKey key, DialogueTickReplay.Card card) {
        if (jobs.size() >= MAX_RUNS) throw new BizException(ErrorCode.CONFLICT, "演示记录达到限额，请稍后重试");
        Job job = new Job(key, card);
        jobs.put(job.id, job);
        Job previous = byCard.put(key, job);
        try {
            job.future = worker.submit(() -> execute(job));
        } catch (RejectedExecutionException ex) {
            jobs.remove(job.id);
            byCard.remove(key, job);
            if (previous != null) byCard.put(key, previous);
            throw new BizException(ErrorCode.CONFLICT, "演示回放队列已满，请稍后重试");
        }
        return job.view();
    }

    public synchronized List<Task> list(String sessionId) {
        UUID owner = requiredUuid(sessionId, "会话");
        purgeExpired();
        return jobs.values().stream().filter(job -> job.key.session().equals(owner))
                .sorted(Comparator.comparingLong((Job job) -> job.createdMs).reversed()
                        .thenComparing(job -> job.id)).map(Job::view).toList();
    }

    public synchronized Task retry(String id, String sessionId) {
        Job job = scoped(id, sessionId);
        if (job.state != State.FAILED && job.state != State.CANCELLED) {
            throw new BizException(ErrorCode.CONFLICT, "仅失败或已取消的演示任务可以重试");
        }
        Job current = byCard.get(job.key);
        return current != null && current != job ? current.view() : enqueue(job.key, job.card);
    }

    public synchronized Task find(String id, String sessionId) {
        return scoped(id, sessionId).view();
    }

    public synchronized Task cancel(String id, String sessionId) {
        Job job = scoped(id, sessionId);
        if (!job.state.terminal()) {
            job.finish(State.CANCELLED);
            job.future.cancel(true);
            if (job.future instanceof Runnable queued) worker.remove(queued);
        }
        return job.view();
    }

    private Job scoped(String id, String sessionId) {
        purgeExpired();
        UUID scope = requiredUuid(sessionId, "会话");
        Job job = jobs.get(requiredUuid(id, "任务"));
        if (job == null || !job.key.session().equals(scope)) throw new BizException(ErrorCode.NOT_FOUND);
        return job;
    }

    private void execute(Job job) {
        synchronized (this) {
            if (job.state != State.QUEUED) return;
            job.state = State.RUNNING;
        }
        try {
            var result = replay.evaluate(job.card, () -> Thread.currentThread().isInterrupted());
            synchronized (this) {
                if (job.state != State.RUNNING) return;
                job.result = result;
                job.finish(State.COMPLETED);
            }
        } catch (RuntimeException error) {
            synchronized (this) {
                if (job.state != State.RUNNING) return;
                log.warn("Synthetic dialogue replay failed ({})", error.getClass().getSimpleName());
                job.error = "演示回放失败，未生成结果";
                job.finish(State.FAILED);
            }
        }
    }

    private void purgeExpired() {
        long now = System.currentTimeMillis();
        var entries = jobs.values().iterator();
        while (entries.hasNext()) {
            Job job = entries.next();
            if (job.state.terminal() && now - job.finishedMs >= TTL_MS) {
                byCard.remove(job.key, job);
                entries.remove();
            }
        }
    }

    private static UUID requiredUuid(String value, String label) {
        try {
            UUID id = UUID.fromString(value);
            if (id.toString().equals(value) && id.version() == 4 && id.variant() == 2) return id;
        } catch (IllegalArgumentException | NullPointerException invalid) {
            // Do not echo user-controlled values.
        }
        throw bad(label + "标识无效");
    }

    private static String cardHash(DialogueTickReplay.Card card) {
        try {
            byte[] canonical = JsonYamlUtils.jsonMapper().writeValueAsBytes(List.of(DATA_VERSION, card));
            return HexFormat.of().formatHex(CryptoHashUtils.sha256Bytes(canonical));
        } catch (IOException e) {
            throw new IllegalStateException("Cannot encode dialogue research card", e);
        }
    }

    @PreDestroy
    void stop() { worker.shutdownNow(); }

    private record RunKey(UUID session, String digest) {}

    private static final class Job {
        private final UUID id = UUID.randomUUID();
        private final RunKey key;
        private final DialogueTickReplay.Card card;
        private final long createdMs = System.currentTimeMillis();
        private long finishedMs;
        private State state = State.QUEUED;
        private Future<?> future;
        private DialogueTickReplay.Result result;
        private String error;

        Job(RunKey key, DialogueTickReplay.Card card) {
            this.key = key;
            this.card = card;
        }

        void finish(State terminal) {
            state = terminal;
            finishedMs = System.currentTimeMillis();
        }

        Task view() { return new Task(id, state, card, DATA_VERSION, key.digest(), createdMs, result, error); }
    }
}
