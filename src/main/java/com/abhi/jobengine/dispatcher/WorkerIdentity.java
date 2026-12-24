package com.abhi.jobengine.dispatcher;

import org.springframework.util.StringUtils;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.UUID;

/**
 * Identity of this application instance, written into {@code locked_by} of the jobs and tenant
 * slots it owns. Ownership checks always combine it with the fencing token, so even a configured
 * id reused after a restart cannot act on the previous process's claims.
 */
public record WorkerIdentity(String id) {

    public WorkerIdentity {
        if (!StringUtils.hasText(id)) {
            throw new IllegalArgumentException("worker id must not be blank");
        }
    }

    /** The configured id, or {@code <host>-<pid>-<random>} when none is configured. */
    public static WorkerIdentity resolve(String configuredId) {
        if (StringUtils.hasText(configuredId)) {
            return new WorkerIdentity(configuredId.trim());
        }
        return new WorkerIdentity(hostName() + "-" + ProcessHandle.current().pid() + "-"
                + UUID.randomUUID().toString().substring(0, 8));
    }

    private static String hostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException ex) {
            return "unknown-host";
        }
    }

    @Override
    public String toString() {
        return id;
    }
}
