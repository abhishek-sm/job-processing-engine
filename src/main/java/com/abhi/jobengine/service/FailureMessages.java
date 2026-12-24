package com.abhi.jobengine.service;

/**
 * Builds the bounded {@code jobs.error_message} text for a failure: exception class names and
 * messages of the failure and its root cause, with control characters removed, at most
 * {@value #MAX_LENGTH} characters. No stack traces, payload or parameter values are included;
 * an exception message that itself embeds sensitive data is the executor's responsibility.
 */
public final class FailureMessages {

    public static final int MAX_LENGTH = 1_000;

    private FailureMessages() {
    }

    public static String describe(Throwable failure) {
        StringBuilder text = new StringBuilder(summary(failure));
        Throwable root = rootCause(failure);
        if (root != failure) {
            text.append("; caused by ").append(summary(root));
        }
        return bound(text.toString());
    }

    /** Collapses control characters and truncates to {@value #MAX_LENGTH} characters. */
    public static String bound(String text) {
        String cleaned = text.replaceAll("\\p{Cntrl}+", " ").strip();
        return cleaned.length() <= MAX_LENGTH ? cleaned : cleaned.substring(0, MAX_LENGTH - 3) + "...";
    }

    private static String summary(Throwable ex) {
        String message = ex.getMessage();
        return message == null || message.isBlank()
                ? ex.getClass().getName()
                : ex.getClass().getName() + ": " + message;
    }

    private static Throwable rootCause(Throwable ex) {
        Throwable root = ex;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root;
    }
}
