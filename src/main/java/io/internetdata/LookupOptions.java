package io.internetdata;

import java.time.Duration;
import java.util.Objects;

/**
 * Per-call overrides for a single lookup. Anything left unset falls back to the client's setting.
 */
public class LookupOptions {
    private Integer retries;
    private Duration requestTimeout;
    private String userAgent;

    /**
     * Retry attempts for a transient failure, for this call only.
     *
     * @throws IllegalArgumentException for a negative count, as the builder's {@code retries}
     *     does, so a bogon or a cached address cannot answer one it would refuse.
     */
    public LookupOptions retries(int retries) {
        if (retries < 0) {
            throw new IllegalArgumentException("retries cannot be negative");
        }
        this.retries = retries;
        return this;
    }

    /**
     * How long one attempt may take, for this call only. The same per-attempt bound as the
     * client's {@link InternetData.Builder#requestTimeout}, so a retry starts a fresh one.
     */
    public LookupOptions requestTimeout(Duration requestTimeout) {
        this.requestTimeout = InternetData.positive(requestTimeout, "requestTimeout");
        return this;
    }

    /**
     * The {@code User-Agent} header of the request you are deciding on, sent as {@code user_agent}.
     * On a paid plan that includes it, the answer then carries {@link
     * Result#userAgent()}: the agent it names, and whether this address bears that out. Empty or
     * null sends none. Sent whatever its length: the API reads its first 1024 characters. A lookup
     * and {@code myIp} carry it in the URL, where one of many kilobytes fails the call, so cut a
     * visitor's header to 1,024 bytes before passing it. An answer for an agent is cached apart
     * from the address's plain answer and from another agent's. A bogon is answered locally and
     * carries none. Only {@code lookup}, {@code myIp} and a batch send one: the AS, domain and
     * entitlement calls refuse it as {@link ErrorKind#BAD_REQUEST}.
     */
    public LookupOptions userAgent(String userAgent) {
        this.userAgent = userAgent;
        return this;
    }

    Integer retriesOrNull() {
        return retries;
    }

    Duration requestTimeoutOrNull() {
        return requestTimeout;
    }

    String userAgentOrNull() {
        return userAgent;
    }
}
