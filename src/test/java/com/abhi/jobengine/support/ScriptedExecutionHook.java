package com.abhi.jobengine.support;

import com.abhi.jobengine.executor.JobExecutionContext;
import com.abhi.jobengine.executor.PlaceholderExecutionHook;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Test stand-in for real job work, called by every placeholder executor. Records each
 * invocation, tracks how many executions overlap (globally and per tenant), and runs a scripted
 * behaviour per job (block on a latch, fail, sleep). One shared instance, so the separate
 * application contexts of the multi-instance test report into the same place.
 */
public final class ScriptedExecutionHook implements PlaceholderExecutionHook {

    public static final ScriptedExecutionHook SHARED = new ScriptedExecutionHook();

    /** What a job does while "executing". */
    @FunctionalInterface
    public interface Behaviour {
        void run(JobExecutionContext context) throws Exception;
    }

    public record Invocation(UUID jobId, String tenantId, int attempt, long fencingToken, String workerId,
                             String threadName) {
    }

    private final Map<UUID, Behaviour> behaviours = new ConcurrentHashMap<>();
    private final List<Invocation> invocations = new CopyOnWriteArrayList<>();
    private final Map<String, AtomicInteger> runningPerTenant = new ConcurrentHashMap<>();
    private final AtomicInteger running = new AtomicInteger();
    private final AtomicInteger maxRunning = new AtomicInteger();
    private final AtomicBoolean tenantOverlap = new AtomicBoolean();
    private volatile Behaviour defaultBehaviour;

    private ScriptedExecutionHook() {
    }

    @Override
    public void onExecute(JobExecutionContext context, Object parameters) throws Exception {
        invocations.add(new Invocation(context.jobId(), context.tenantId(), context.attempt(),
                context.fencingToken(), context.workerId(), Thread.currentThread().getName()));
        AtomicInteger tenantRunning = runningPerTenant.computeIfAbsent(context.tenantId(), t -> new AtomicInteger());
        if (tenantRunning.incrementAndGet() > 1) {
            tenantOverlap.set(true);
        }
        maxRunning.accumulateAndGet(running.incrementAndGet(), Math::max);
        try {
            Behaviour behaviour = behaviours.getOrDefault(context.jobId(), defaultBehaviour);
            if (behaviour != null) {
                behaviour.run(context);
            }
        } finally {
            running.decrementAndGet();
            tenantRunning.decrementAndGet();
        }
    }

    public void script(UUID jobId, Behaviour behaviour) {
        behaviours.put(jobId, behaviour);
    }

    public void scriptDefault(Behaviour behaviour) {
        this.defaultBehaviour = behaviour;
    }

    public List<Invocation> invocations() {
        return List.copyOf(invocations);
    }

    public List<Invocation> invocationsOf(UUID jobId) {
        return invocations.stream().filter(invocation -> invocation.jobId().equals(jobId)).toList();
    }

    public List<UUID> executionOrder(String tenantId) {
        return invocations.stream().filter(invocation -> invocation.tenantId().equals(tenantId))
                .map(Invocation::jobId).toList();
    }

    public int maxConcurrentExecutions() {
        return maxRunning.get();
    }

    /** Whether two executions of one tenant were ever inside the executor at the same time. */
    public boolean tenantOverlapObserved() {
        return tenantOverlap.get();
    }

    public void reset() {
        behaviours.clear();
        invocations.clear();
        runningPerTenant.clear();
        running.set(0);
        maxRunning.set(0);
        tenantOverlap.set(false);
        defaultBehaviour = null;
    }
}
