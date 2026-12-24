package com.abhi.jobengine.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class FailureMessagesTests {

    @Test
    void namesTheFailureAndItsRootCause() {
        RuntimeException failure = new RuntimeException("outer", new IllegalStateException("inner",
                new java.net.SocketTimeoutException("read timed out")));

        assertThat(FailureMessages.describe(failure)).isEqualTo(
                "java.lang.RuntimeException: outer; caused by java.net.SocketTimeoutException: read timed out");
    }

    @Test
    void boundsLengthAndStripsControlCharacters() {
        String described = FailureMessages.describe(new RuntimeException("line1\nline2\t" + "x".repeat(5_000)));

        assertThat(described).hasSize(FailureMessages.MAX_LENGTH).endsWith("...").doesNotContain("\n", "\t");
        assertThat(FailureMessages.describe(new RuntimeException())).isEqualTo("java.lang.RuntimeException");
    }
}
