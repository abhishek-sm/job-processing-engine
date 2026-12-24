package com.abhi.jobengine.executor;

/**
 * Optional bean that the placeholder executors call while "executing", so tests can make a
 * placeholder job take a controlled amount of time, block on a latch, or fail with a chosen
 * exception. Production defines no such bean, and placeholders then return immediately.
 * Remove together with the placeholders once real executors exist.
 */
@FunctionalInterface
public interface PlaceholderExecutionHook {

    void onExecute(JobExecutionContext context, Object parameters) throws Exception;
}
