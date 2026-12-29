package io.internetdata;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Ticker;

import io.internetdata.api.EntitlementApi;
import io.internetdata.api.LookupApi;
import io.internetdata.internal.ApiClient;
import io.internetdata.model.BatchLookupError;
import io.internetdata.model.BatchLookupRequest;
import io.internetdata.model.BatchLookupResponse;
import io.internetdata.model.BatchLookupResponseResultsValue;
import io.internetdata.model.Entitlement;
import io.internetdata.model.LookupResponse;

import java.io.UncheckedIOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;

/**
 * A client for the InternetData API.
 *
 * <p>Build one with {@link #builder()} and keep it: it owns a connection pool, a cache and a
 * thread pool, all of which are wasted if it is rebuilt per request. It is thread safe.
 *
 * <p>The cache is per instance, so an answer is never shared between two clients holding different
 * API keys and therefore entitled to different fields.
 *
 * <p>The database endpoints hang off {@link #database()}, and the OAuth sign-in off {@link #oauth()}.
 * Pass the API key you were issued: create a free one in the console at
 * https://app.internetdata.io.
 */
public final class InternetData implements AutoCloseable {
    public static final String DEFAULT_BASE_URL = "https://api.internetdata.io";

    // The most addresses POST /batch takes in one call; a larger batch is sent in chunks of this
    // size.
    private static final int BATCH_MAX = 1000;

    // The longest body POST /batch reads: a longer one is refused whole, with a 413.
    private static final int BATCH_MAX_BYTES = 512 * 1024;

    // A batch's body before any entry is in it.
    // A surrogate with no partner: the pattern reads by code point, so a whole pair never matches.
    private static final Pattern LONE_SURROGATE = Pattern.compile("[\\x{D800}-\\x{DFFF}]");
    private static final String BATCH_ENVELOPE = "{\"ips\":[],\"user_agents\":{}}";

    // The longest a cached answer whose cap_reached is true is kept.
    static final Duration REDUCED_LIFE = Duration.ofSeconds(60);

    // The shortest TTL a cache is built with: a millisecond, below which an answer is gone before a
    // repeat can ask for it.
    private static final Duration MIN_CACHE_TTL = Duration.ofMillis(1);

    // The OAuth server's host is the API's apex: `api.` dropped and `api-<env>.` becoming `<env>.`.
    private static final Pattern API_HOST = Pattern.compile("(?i)(https?://)api(?:-([^./:@]+))?\\.(.+)");

    private final ApiClient api;
    // The one configured mapper: ApiClient.getObjectMapper() answers a new copy each time, which has to
    // learn every model again.
    private final ObjectMapper mapper;
    private final LookupApi lookupApi;
    private final EntitlementApi entitlementApi;
    private final DatabaseApi database;
    private final OauthApi oauth;
    // Keyed on the address and the user agent sent with it: an answer for an agent carries that
    // agent's verdict, so it is never served for the address's plain lookup or another agent's.
    private final Cache<Key, Result> cache;
    // The requests in the air, by address and agent, so concurrent misses for one pair share one
    // request: a lookup's, or the batch chunk carrying it. Only used with a cache, since without
    // one every lookup is served. Guarded by synchronizing on the map itself.
    private final Map<Key, CompletableFuture<Result>> flights = new HashMap<>();
    private final Semaphore gate;
    private final ExecutorService ownedExecutor;
    private final Executor executor;
    private final int retries;
    private final Duration requestTimeout;

    private InternetData(Builder b) {
        HttpClient http = new DeadlineHttpClient(b.httpClient != null ? b.httpClient : defaultHttpClient());
        this.mapper = readingLongNames(RequiredMembers.configure(ApiClient.createDefaultObjectMapper()));
        this.api = new ApiClient(new FixedHttpClientBuilder(http), mapper, b.baseUrl);
        api.setReadTimeout(b.requestTimeout);
        api.setResponseInterceptor(response -> Wire.ANSWERED.set(response.statusCode()));
        if (b.apiKey != null) {
            // The `native` generator emits no auth plumbing at all, so the key goes on by hand.
            // Skipped entirely without one: `Authorization: Bearer ` with nothing after it reads
            // as a wrong key, not none.
            api.setRequestInterceptor(rb -> rb.header("Authorization", "Bearer " + b.apiKey));
        }

        this.lookupApi = new LookupApi(api);
        this.entitlementApi = new EntitlementApi(api);
        this.retries = b.retries;
        this.requestTimeout = b.requestTimeout;
        this.database = new DatabaseApi(api, b.retries);
        this.oauth = new OauthApi(http, api.getObjectMapper(), apexOf(b.baseUrl), b.retries,
                b.requestTimeout, OauthApi.SYSTEM);
        this.cache = b.cacheEnabled
                ? Caffeine.newBuilder().maximumSize(b.cacheSize).ticker(b.cacheTicker)
                        .expireAfter(new AnswerLife(nanosOf(b.cacheTtl))).build()
                : null;
        this.gate = new Semaphore(b.concurrency);
        this.ownedExecutor = b.executor == null ? Executors.newCachedThreadPool(daemonThreads()) : null;
        this.executor = b.executor != null ? b.executor : this.ownedExecutor;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** A client with every default, for the given API key. */
    public static InternetData create(String apiKey) {
        return builder().apiKey(apiKey).build();
    }

    /** A client with every default setting. Pass your API key to {@link #create(String)}. */
    public static InternetData create() {
        return builder().build();
    }

    /**
     * Whether an address is private, loopback, link-local, documentation, multicast or otherwise
     * not routable, including the IPv6 equivalents and the 6to4 and Teredo ranges.
     *
     * <p>These are the addresses {@link #lookup(String)} answers locally. Exposed here so the check
     * is reachable from the client you already hold; {@link Bogon#isBogon(String)} is the same
     * check without one.
     */
    public boolean isBogon(String ip) {
        return Bogon.isBogon(ip);
    }

    /** What every database says about one address, with the client's defaults. */
    public Result lookup(String ip) {
        return lookup(ip, new LookupOptions());
    }

    /**
     * What every database says about one address.
     *
     * <p>A bogon is answered locally and never reaches the network. Everything else is served, then
     * cached for this instance.
     *
     * @throws CappedAnswerException.ForAddress {@link ErrorKind#QUOTA_EXCEEDED}, never retried, for
     *     an answer whose {@code cap_reached} is true (none is today), fresh or from the cache:
     *     {@code result()} holds the answer. A spent quota (the organization's, or with no key the
     *     address's own) is a 429 without {@code Retry-After}, an {@link InternetDataException} of
     *     the same kind.
     * @throws InternetDataException {@link ErrorKind#BAD_REQUEST}, before anything is sent, for a
     *     string that is not an IP address: look up an AS with {@link #lookupAsn(long)}, and a domain
     *     with {@link #lookupDomain(String)}. An IPv4 address with a leading zero is refused too. The
     *     message holds none of the string, which a visitor may have written.
     */
    public Result lookup(String ip, LookupOptions options) {
        Objects.requireNonNull(ip, "ip");
        Objects.requireNonNull(options, "options");
        // Judged, cached and sent as the IPv4 address it carries, if it is mapped, and as one text
        // whatever the spelling of an IPv6 address; a bogon answers with the address as it was read.
        String carried = Bogon.unmapped(ip);
        if (!Bogon.isAddress(carried)) {
            // The API answers an AS or a domain at this path too, as an answer this call cannot
            // read, so one sent here would come back as three retried SERVER_ERRORs.
            throw new InternetDataException(ErrorKind.BAD_REQUEST,
                    "not an IP address: look up an AS with lookupAsn, and a domain with lookupDomain");
        }
        if (Bogon.isBogon(carried)) {
            // Answered here, so it carries no user agent verdict and sends nothing.
            return Result.bogon(carried);
        }
        return lookup(new Key(Bogon.canonical(carried), agentOf(options.userAgentOrNull())), options);
    }

    private Result lookup(Key key, LookupOptions options) {
        if (cache == null) {
            return fetch(key, options);
        }
        CompletableFuture<Result> led;
        while (true) {
            CompletableFuture<Result> flight = null;
            Result hit;
            synchronized (flights) {
                // Checked under the lock: a request that lands caches its answer before it leaves
                // the board, so a miss here with nothing on the board means nobody is asking.
                hit = cache.getIfPresent(key);
                if (hit == null) {
                    flight = flights.get(key);
                    if (flight == null) {
                        led = new CompletableFuture<>();
                        flights.put(key, led);
                        break;
                    }
                }
            }
            // Copied outside the lock, which every address shares.
            if (hit != null) {
                return CappedAnswerException.check(copyOf(hit));
            }
            try {
                return copyOf(await(flight));
            } catch (CappedAnswerException.ForAddress capped) {
                // What the request failed with holds an answer the cache or another waiter has too.
                throw new CappedAnswerException.ForAddress(copyOf(capped.result()));
            } catch (CancellationException e) {
                // The call that led it was interrupted, which is no answer for this one: ask again.
            }
        }
        try {
            Result result = fetch(key, options);
            land(key, led, result, null);
            return copyOf(result);
        } catch (RuntimeException | Error e) {
            land(key, led, null, e);
            throw e;
        }
    }

    // An answer the cache holds is never handed to a caller itself.
    private Result copyOf(Result kept) {
        return kept.copy(mapper);
    }

    // One GET for one address and agent, cached once it answers, a capped answer too: it raises
    // after it is cached, so a repeat within its minute raises again without a request.
    private Result fetch(Key key, LookupOptions options) {
        LookupApi wire = lookupApi(options, key.agent());
        Result result = Wire.execute(retries(options),
                () -> Result.of(Wire.answer(wire.lookupIpWithHttpInfo(key.ip(), null), "lookup answer")));
        if (cache != null) {
            cache.put(key, result);
            CappedAnswerException.check(copyOf(result));
            return result;
        }
        return CappedAnswerException.check(result);
    }

    // Waits for a request another call is making, interruptibly: its failure is this call's
    // failure, and an interrupted leader surfaces as a CancellationException, meaning ask again.
    private static Result await(CompletableFuture<Result> flight) {
        try {
            return flight.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InternetDataException(ErrorKind.NETWORK, "interrupted while waiting for a lookup", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new InternetDataException(ErrorKind.NETWORK, String.valueOf(cause), cause);
        }
    }

    // Takes a request off the board and hands its outcome to everyone waiting on it. A failure is
    // passed on and never cached. A leader that failed because its thread was interrupted cancels
    // the flight instead, which sends each waiter to ask again rather than fail with it. Called
    // after the answer is cached, so nobody finds the board and the cache both empty for an
    // address that has just been answered.
    private void land(Key key, CompletableFuture<Result> flight, Result result, Throwable error) {
        synchronized (flights) {
            if (flights.get(key) == flight) {
                flights.remove(key);
            }
        }
        if (result != null) {
            flight.complete(result);
        } else if (error == null || Thread.currentThread().isInterrupted()) {
            flight.cancel(false);
        } else {
            flight.completeExceptionally(error);
        }
    }

    /** Look up the address this client is calling from, with the client's defaults. */
    public Result myIp() {
        return myIp(new LookupOptions());
    }

    /**
     * Look up the address this client is calling from.
     *
     * <p>The same answer {@code lookup} would give for that address, at the same cost against your
     * organization's quota. The address is the one our edge observed, so a call made through a proxy or a VPN
     * reports the exit it left through - usually the point of asking.
     *
     * <p>Deliberately NOT cached. The cache is keyed by address, and which address this is IS the
     * question: a machine that moves between networks would otherwise be told where it used to be.
     *
     * @throws CappedAnswerException.ForAddress for an answer whose {@code cap_reached} is true (none
     *     is today), as {@link #lookup(String, LookupOptions)} does.
     */
    public Result myIp(LookupOptions options) {
        Objects.requireNonNull(options, "options");
        LookupApi wire = lookupApi(options, agentOf(options.userAgentOrNull()));
        return CappedAnswerException.check(Wire.execute(retries(options),
                () -> Result.of(Wire.answer(wire.lookupMyIpWithHttpInfo(null), "lookup answer"))));
    }

    public CompletableFuture<Result> myIpAsync() {
        return myIpAsync(new LookupOptions());
    }

    public CompletableFuture<Result> myIpAsync(LookupOptions options) {
        return async(() -> myIp(options));
    }

    /** What this client's key is entitled to, with the client's defaults. */
    public Entitlement myEntitlement() {
        return myEntitlement(new LookupOptions());
    }

    /**
     * What this client's key is entitled to, and how much of it has been used.
     *
     * <p>Named for what it answers rather than {@code me}, which sits one letter from {@code myIp}
     * and means something quite different: one is which address you are calling FROM, the other is
     * what the key you are calling WITH may spend.
     *
     * <p>Needs an API key.
     *
     * <p>Usage counts against your organization's quota, from {@code window_start} to
     * {@code window_end}, and it is the same number a lookup is gated on. It can lag by a few
     * seconds, because requests are counted in memory and flushed in aggregate.
     *
     * <p>Deliberately NOT cached: the whole point is what has been spent, and a cached answer is a
     * wrong one within seconds of the next request.
     */
    public Entitlement myEntitlement(LookupOptions options) {
        Objects.requireNonNull(options, "options");
        refuseAgent(options, "an entitlement");
        ApiClient scoped = scoped(options, null);
        EntitlementApi wire = scoped == api ? entitlementApi : new EntitlementApi(scoped);
        return Wire.execute(retries(options),
                () -> Wire.answer(wire.myEntitlementWithHttpInfo(), "entitlement"));
    }

    public CompletableFuture<Entitlement> myEntitlementAsync() {
        return myEntitlementAsync(new LookupOptions());
    }

    public CompletableFuture<Entitlement> myEntitlementAsync(LookupOptions options) {
        return async(() -> myEntitlement(options));
    }

    public CompletableFuture<Result> lookupAsync(String ip) {
        return lookupAsync(ip, new LookupOptions());
    }

    public CompletableFuture<Result> lookupAsync(String ip, LookupOptions options) {
        return async(() -> lookup(ip, options));
    }

    /** What every database says about one AS, with the client's defaults. */
    public AsnResult lookupAsn(long asn) {
        return lookupAsn(asn, new LookupOptions());
    }

    /**
     * What every database says about one AS.
     *
     * <p>The number is sent as given, and the API refuses one it cannot read as a
     * {@link ErrorKind#BAD_REQUEST}. Not cached, and not batched.
     *
     * @throws CappedAnswerException.ForAsn for an answer whose {@code cap_reached} is true (none is
     *     today).
     */
    public AsnResult lookupAsn(long asn, LookupOptions options) {
        Objects.requireNonNull(options, "options");
        refuseAgent(options, "an AS lookup");
        LookupApi wire = lookupApi(options, null);
        String number = Long.toString(asn);
        return CappedAnswerException.check(Wire.execute(retries(options),
                () -> AsnResult.of(Wire.answer(wire.lookupAsnWithHttpInfo(number), "AS answer"))));
    }

    public CompletableFuture<AsnResult> lookupAsnAsync(long asn) {
        return lookupAsnAsync(asn, new LookupOptions());
    }

    public CompletableFuture<AsnResult> lookupAsnAsync(long asn, LookupOptions options) {
        return async(() -> lookupAsn(asn, options));
    }

    /** What every database says about one domain, with the client's defaults. */
    public DomainResult lookupDomain(String domain) {
        return lookupDomain(domain, new LookupOptions());
    }

    /**
     * What every database says about one domain.
     *
     * <p>The domain is sent as given, escaped for the path; the API normalizes it, and refuses one
     * it cannot read as a {@link ErrorKind#BAD_REQUEST}. Not cached, and not batched.
     *
     * @throws CappedAnswerException.ForDomain for an answer whose {@code cap_reached} is true (none
     *     is today).
     */
    public DomainResult lookupDomain(String domain, LookupOptions options) {
        Objects.requireNonNull(domain, "domain");
        Objects.requireNonNull(options, "options");
        refuseAgent(options, "a domain lookup");
        LookupApi wire = lookupApi(options, null);
        return CappedAnswerException.check(Wire.execute(retries(options),
                () -> DomainResult.of(Wire.answer(wire.lookupDomainWithHttpInfo(domain), "domain answer"))));
    }

    public CompletableFuture<DomainResult> lookupDomainAsync(String domain) {
        return lookupDomainAsync(domain, new LookupOptions());
    }

    public CompletableFuture<DomainResult> lookupDomainAsync(String domain, LookupOptions options) {
        return async(() -> lookupDomain(domain, options));
    }

    /** Look many addresses up concurrently, with the client's defaults. */
    public LinkedHashMap<String, BatchResult> lookupBatch(Collection<String> ips) {
        return lookupBatch(ips, new BatchOptions());
    }

    /**
     * Look many addresses up in as few requests as possible.
     *
     * <p>Takes any number of addresses: sending them in chunks the endpoint accepts is this
     * method's job, not the caller's.
     *
     * <p>Bogons are answered locally and cached answers are reused; everything else goes to the
     * batch endpoint in chunks of up to 1000 addresses and 512 KB of body, so an over-long line
     * never fails the others, with at most {@code concurrency} chunks in flight. Keyed by address
     * rather than positional, so duplicates in the input collapse to a single entry and the caller
     * never has to line two lists up. An address that fails carries its
     * error as its value, so one bad entry cannot lose the rest of the answers: the API reports a
     * per-entry failure with the status the single lookup would have answered, and a chunk that
     * fails as a whole marks every address in it. Iteration order is the order the addresses were
     * first seen in the input. The batch endpoint needs a paid plan: a free-plan key's request of
     * two or more is a {@link ErrorKind#BAD_REQUEST} (HTTP 402). A request of one address is
     * answered as its lookup would be. An entry the API refuses for a spent quota is that address's
     * error, {@link ErrorKind#QUOTA_EXCEEDED}, and the batch still returns. An entry answered with
     * {@code cap_reached} true (none is today) is that address's {@link
     * CappedAnswerException.ForAddress}, fresh or from the cache.
     */
    public LinkedHashMap<String, BatchResult> lookupBatch(Collection<String> ips, BatchOptions options) {
        Objects.requireNonNull(ips, "ips");
        Objects.requireNonNull(options, "options");
        Integer perCall = options.concurrencyOrNull();
        if (perCall != null && perCall < 1) {
            // A semaphore with no permits admits no chunk, so the batch would wait forever.
            throw new InternetDataException(ErrorKind.BAD_REQUEST,
                    "concurrency must be at least 1, got " + perCall);
        }
        // A per-call concurrency gets its OWN semaphore. Reusing the instance's would silently cap
        // the override at the client's setting, which passes any test that does not measure peak.
        Semaphore limit = perCall == null ? gate : new Semaphore(perCall);

        // An IPv4-mapped address is sent as the address it carries, and an IPv6 one as one text, once
        // however many of its spellings were asked with one agent, and answered under each one asked.
        // Each address goes with the agent userAgents names for it as given, else the batch's userAgent.
        LinkedHashSet<String> asked = new LinkedHashSet<>(ips);
        Map<String, String> agents = options.userAgentsOrEmpty();
        String everyAgent = agentOf(options.userAgentOrNull());
        Map<String, Key> keyOf = new HashMap<>();
        LinkedHashSet<Key> unique = new LinkedHashSet<>();
        for (String ip : asked) {
            String agent = agents.containsKey(ip) ? agentOf(agents.get(ip)) : everyAgent;
            String carried = Bogon.unmapped(ip);
            Key key = new Key(Bogon.isBogon(carried) ? carried : Bogon.canonical(carried), agent);
            keyOf.put(ip, key);
            unique.add(key);
        }
        Map<Key, BatchResult> answers = new HashMap<>();
        List<Key> pending = new ArrayList<>();
        // An address already in the air is awaited rather than sent again, and every address this
        // batch sends is boarded before a chunk is built, so a lookup arriving meanwhile awaits the
        // batch's answer.
        Map<Key, CompletableFuture<Result>> joined = new LinkedHashMap<>();
        Map<Key, CompletableFuture<Result>> boarded = new HashMap<>();
        BatchResult agentTooLong = BatchResult.failed(new InternetDataException(
                ErrorKind.BAD_REQUEST, "the user agent is too long for a request"));
        for (Key key : unique) {
            // What is no address is sent, so the API's refusal comes back under it.
            if (Bogon.isAddress(key.ip()) && Bogon.isBogon(key.ip())) {
                answers.put(key, BatchResult.found(Result.bogon(key.ip())));
                continue;
            }
            if (noBodyHoldsAgent(key)) {
                answers.put(key, agentTooLong);
                continue;
            }
            if (cache != null) {
                synchronized (flights) {
                    Result hit = cache.getIfPresent(key);
                    if (hit != null) {
                        answers.put(key, entryOf(hit));
                        continue;
                    }
                    CompletableFuture<Result> inAir = flights.get(key);
                    if (inAir != null) {
                        joined.put(key, inAir);
                        continue;
                    }
                    CompletableFuture<Result> flight = new CompletableFuture<>();
                    flights.put(key, flight);
                    boarded.put(key, flight);
                }
            }
            pending.add(key);
        }

        LookupApi wire = lookupApi(options, null);
        int callRetries = retries(options);
        try {
            List<CompletableFuture<Map<Key, BatchResult>>> chunks = new ArrayList<>();
            for (List<Key> chunk : chunks(pending)) {
                chunks.add(submit(limit, chunk, wire, callRetries, boarded));
            }
            for (CompletableFuture<Map<Key, BatchResult>> chunk : chunks) {
                answers.putAll(chunk.join());
            }
        } catch (RuntimeException | Error e) {
            // A chunk that never answered still releases whoever waits on its addresses. Landing
            // twice is harmless: a flight takes its first outcome only.
            boarded.forEach((key, flight) -> land(key, flight, null, null));
            throw e;
        }
        joined.forEach((key, flight) -> answers.put(key, awaitForBatch(key, flight, options)));
        LinkedHashMap<String, BatchResult> out = new LinkedHashMap<>();
        for (String ip : asked) {
            BatchResult answer = answers.get(keyOf.get(ip));
            out.put(ip, cache == null ? answer : copyOf(answer));
        }
        return out;
    }

    // Chunks of up to 1000 that each hold an address once, since a request keys its answers and its
    // user_agents by address: one address asked with two agents goes in two requests. Each is also
    // held to the body the API reads, so over-long lines never take the rest down with them. One too
    // long on its own is sent alone, and the API's 413 is its error.
    private List<List<Key>> chunks(List<Key> pending) {
        Map<String, Integer> seen = new HashMap<>();
        List<List<Key>> rounds = new ArrayList<>();
        for (Key key : pending) {
            int round = seen.merge(key.ip(), 1, Integer::sum) - 1;
            if (round == rounds.size()) {
                rounds.add(new ArrayList<>());
            }
            rounds.get(round).add(key);
        }
        List<List<Key>> out = new ArrayList<>();
        for (List<Key> round : rounds) {
            int from = 0;
            long bytes = BATCH_ENVELOPE.length();
            for (int i = 0; i < round.size(); i++) {
                long entry = entryBytes(round.get(i));
                if (i > from && (i - from == BATCH_MAX || bytes + entry > BATCH_MAX_BYTES)) {
                    out.add(List.copyOf(round.subList(from, i)));
                    from = i;
                    bytes = BATCH_ENVELOPE.length();
                }
                bytes += entry;
            }
            out.add(List.copyOf(round.subList(from, round.size())));
        }
        return out;
    }

    // Whether the agent alone puts a request for this address past what the API reads, so every such
    // request would be refused. An address too long by itself is still sent, for the API to refuse.
    private boolean noBodyHoldsAgent(Key key) {
        return key.agent() != null
                && BATCH_ENVELOPE.length() + entryBytes(key) > BATCH_MAX_BYTES
                && BATCH_ENVELOPE.length() + jsonBytes(key.ip()) + 1 <= BATCH_MAX_BYTES;
    }

    // What one address adds to a body: its text and a comma in `ips`, and the text again beside its
    // agent in `user_agents`. Measured one entry at a time, never by serializing a whole chunk of
    // enormous lines at once.
    private long entryBytes(Key key) {
        long ip = jsonBytes(key.ip());
        return ip + 1 + (key.agent() == null ? 0 : ip + jsonBytes(key.agent()) + 2);
    }

    // A text's length in the body, as the request's own mapper escapes it. One longer than any body
    // is not serialized at all, since it takes a byte a character at least.
    private long jsonBytes(String text) {
        if (text.length() > BATCH_MAX_BYTES) {
            return text.length();
        }
        try {
            return mapper.writeValueAsBytes(text).length;
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }

    public CompletableFuture<LinkedHashMap<String, BatchResult>> lookupBatchAsync(Collection<String> ips) {
        return lookupBatchAsync(ips, new BatchOptions());
    }

    /**
     * The same batch off the calling thread.
     *
     * <p>A supplied executor must be able to grow: this coordinator occupies one of its threads
     * while the lookups occupy the rest, so a fixed pool can deadlock. The default executor and a
     * virtual-thread executor are both fine.
     */
    public CompletableFuture<LinkedHashMap<String, BatchResult>> lookupBatchAsync(
            Collection<String> ips, BatchOptions options) {
        return async(() -> lookupBatch(ips, options));
    }

    /**
     * The database endpoints: what you may see, what is inside one, and how to fetch it, for keys
     * that carry the {@code db.download} scope.
     *
     * <p>They sit behind a second level rather than on this class because the sibling VPNDetection
     * library keeps the same calls under {@code client.database()}, and a reader holding both
     * should not have to remember which brand spells the same operation which way.
     */
    public DatabaseApi database() {
        return database;
    }

    /**
     * Sign a person in with OAuth's device flow, so a program on their machine is handed one of their
     * API keys instead of asking them to paste it. These requests never carry this client's key, so a
     * client built without one serves them the same.
     *
     * <p>They go to the API's apex, where the authorization server is: {@code https://internetdata.io}
     * for the default base URL. A host whose first label is {@code api} loses it, one whose first
     * label is {@code api-<env>} has it read as {@code <env>}, and any other base URL is used as given.
     */
    public OauthApi oauth() {
        return oauth;
    }

    /**
     * Releases the thread pool this client created. A supplied executor is left alone.
     *
     * <p>After it, a call that needs that pool, an {@code Async} one or a batch with an address to
     * send, throws an {@link InternetDataException} saying the client is closed.
     */
    @Override
    public void close() {
        if (ownedExecutor != null) {
            ownedExecutor.shutdown();
        }
    }

    // Trimmed, so a key read from a file loses its newline, and blanks alone are no key. A control
    // character left inside failed every call with the JDK's raw IllegalArgumentException, which
    // quoted the key, or went out on the wire, a tab as itself and a C1 control as `?` (2.4.4,
    // measured 2026-10-13), so it is refused here, naming the cause and not the key. The JDK sends a
    // header as ASCII, so `é` went out as `?` and `中` failed every call the same raw way (2.6.1,
    // measured 2026-10-26): any character past ASCII is refused too.
    static String apiKeyOf(String key) {
        String trimmed = key == null ? "" : key.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("the API key holds a control character");
        }
        if (trimmed.chars().anyMatch(c -> c > 0x7f)) {
            throw new IllegalArgumentException("the API key holds a character outside ASCII");
        }
        return trimmed;
    }

    // The OAuth server's base URL for an API base URL.
    static String apexOf(String baseUrl) {
        Matcher m = API_HOST.matcher(baseUrl);
        if (!m.matches()) {
            return baseUrl;
        }
        return m.group(1) + (m.group(2) == null ? "" : m.group(2) + ".") + m.group(3);
    }

    static Duration positive(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        try {
            // The deadline DeadlineHttpClient races is counted in nanoseconds.
            value.toNanos();
        } catch (ArithmeticException tooLong) {
            throw new IllegalArgumentException(name + " is too long to count in nanoseconds", tooLong);
        }
        return value;
    }

    // A batch's errors are keyed by each address as sent, and Jackson refuses a member name past 50,000
    // characters, which failed every address answered beside such a line.
    private static ObjectMapper readingLongNames(ObjectMapper mapper) {
        JsonFactory factory = mapper.getFactory();
        factory.setStreamReadConstraints(
                factory.streamReadConstraints().rebuild().maxNameLength(BATCH_MAX_BYTES).build());
        return mapper;
    }

    private int retries(LookupOptions options) {
        Integer perCall = options.retriesOrNull();
        return perCall != null ? perCall : retries;
    }

    private LookupApi lookupApi(LookupOptions options, String agent) {
        ApiClient scoped = scoped(options, agent);
        return scoped == api ? lookupApi : new LookupApi(scoped);
    }

    // A generated API class reads its timeout once, when it is built, so a per-call timeout needs
    // an instance of its own. That is a handful of field copies over the SAME HttpClient, not a
    // second connection pool. So does a user agent, whose query parameter is set here rather than
    // by the generated layer: URLEncoder leaves `*` literal and sends a lone surrogate as `?`, so it
    // is percent-encoded over UTF-8 with only A-Z a-z 0-9 - . _ ~ literal, and sent at any length.
    private ApiClient scoped(LookupOptions options, String agent) {
        Duration perCall = options.requestTimeoutOrNull();
        boolean ownTimeout = perCall != null && !perCall.equals(requestTimeout);
        if (!ownTimeout && agent == null) {
            return api;
        }
        ApiClient scoped = new ApiClient(new FixedHttpClientBuilder(api.getHttpClient()),
                mapper, api.getBaseUri());
        scoped.setReadTimeout(ownTimeout ? perCall : requestTimeout);
        scoped.setResponseInterceptor(api.getResponseInterceptor());
        Consumer<HttpRequest.Builder> key = api.getRequestInterceptor();
        if (agent == null) {
            scoped.setRequestInterceptor(key);
            return scoped;
        }
        String query = "user_agent=" + OauthApi.percentEncode("userAgent", agent);
        scoped.setRequestInterceptor(rb -> {
            URI uri = rb.build().uri();
            rb.uri(URI.create(uri + (uri.getRawQuery() == null ? "?" : "&") + query));
            if (key != null) {
                key.accept(rb);
            }
        });
        return scoped;
    }

    // The permit is taken on the CALLING thread, before the task is handed to the executor, so at
    // most `concurrency` chunks ever exist. Acquiring inside the task would queue every chunk at
    // once and let a large batch conjure a thread per chunk.
    private CompletableFuture<Map<Key, BatchResult>> submit(Semaphore limit, List<Key> chunk,
            LookupApi wire, int callRetries, Map<Key, CompletableFuture<Result>> boarded) {
        try {
            limit.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            // This batch was interrupted: whoever waits on these addresses asks again.
            for (Key key : chunk) {
                CompletableFuture<Result> flight = boarded.get(key);
                if (flight != null) {
                    land(key, flight, null, null);
                }
            }
            return CompletableFuture.completedFuture(failedChunk(chunk,
                    new InternetDataException(ErrorKind.NETWORK, "interrupted while starting a batch", e)));
        }
        Supplier<Map<Key, BatchResult>> work = () -> {
            try {
                Map<Key, BatchResult> answered = lookupChunk(chunk, wire, callRetries);
                answered.forEach((key, answer) -> {
                    CompletableFuture<Result> flight = boarded.get(key);
                    if (flight != null) {
                        land(key, flight, answer.result().orElse(null), answer.error().orElse(null));
                    }
                });
                return answered;
            } finally {
                limit.release();
            }
        };
        try {
            return async(work);
        } catch (RuntimeException e) {
            // A chunk the executor never took has nothing to give its slot back.
            limit.release();
            throw e;
        }
    }

    // Work for this client's threads. Once close() has stopped its own pool, the JDK's refusal says
    // nothing about why; a supplied executor's refusal is its own, and is passed on.
    private <T> CompletableFuture<T> async(Supplier<T> work) {
        try {
            return CompletableFuture.supplyAsync(work, executor);
        } catch (RejectedExecutionException e) {
            if (ownedExecutor != null && ownedExecutor.isShutdown()) {
                throw new InternetDataException(ErrorKind.BAD_REQUEST, "the client is closed", e);
            }
            throw e;
        }
    }

    // A batch's answer for an address a lookup was already fetching. Should that lookup be
    // interrupted, the address is asked again, as a lookup of its own under this batch's options.
    private BatchResult awaitForBatch(Key key, CompletableFuture<Result> flight, BatchOptions options) {
        try {
            try {
                return BatchResult.found(await(flight));
            } catch (CancellationException e) {
                return BatchResult.found(lookup(key, options));
            }
        } catch (InternetDataException e) {
            return BatchResult.failed(e);
        }
    }

    // One POST /batch, mapped back onto the addresses it was asked about. A chunk-level failure -
    // the call refused, the transport failing, the retries exhausted - becomes every address's
    // error, exactly as it would have been had each been looked up alone.
    private Map<Key, BatchResult> lookupChunk(List<Key> chunk, LookupApi wire, int callRetries) {
        BatchLookupResponse body;
        try {
            List<String> ips = new ArrayList<>(chunk.size());
            Map<String, String> agents = new LinkedHashMap<>();
            for (Key key : chunk) {
                ips.add(key.ip());
                if (key.agent() != null) {
                    agents.put(key.ip(), key.agent());
                }
            }
            // Keyed by each address as `ips` sends it, and only in a chunk where one carries an
            // agent: the generated request starts user_agents as an empty map, which would go out
            // on every batch, as it does asns and domains.
            BatchLookupRequest request = new BatchLookupRequest().ips(ips).asns(null).domains(null)
                    .userAgents(agents.isEmpty() ? null : agents);
            body = Wire.execute(callRetries,
                    () -> Wire.answer(wire.lookupBatchWithHttpInfo(request), "batch answer"));
        } catch (InternetDataException e) {
            return failedChunk(chunk, e);
        }
        Map<String, BatchLookupResponseResultsValue> served =
                body.getResults() == null ? Map.of() : body.getResults();
        Map<String, BatchLookupError> failed = body.getErrors() == null ? Map.of() : body.getErrors();
        Map<Key, BatchResult> out = new HashMap<>();
        for (Key key : chunk) {
            String ip = key.ip();
            BatchLookupResponseResultsValue value = served.get(ip);
            if (value != null && value.getActualInstance() instanceof LookupResponse answer) {
                Result result = Result.of(answer);
                if (cache != null) {
                    cache.put(key, result);
                }
                out.put(key, entryOf(result));
                continue;
            }
            BatchLookupError entry = failed.get(ip);
            if (entry != null) {
                int status = entry.getStatus() == null ? 500 : entry.getStatus();
                out.put(key, BatchResult.failed(Wire.fromEntry(status, entry.getError())));
                continue;
            }
            out.put(key, BatchResult.failed(new InternetDataException(
                    ErrorKind.SERVER_ERROR, "the batch answer did not include " + ip, 200, null, null)));
        }
        return out;
    }

    private BatchResult copyOf(BatchResult kept) {
        if (kept.error().orElse(null) instanceof CappedAnswerException.ForAddress capped) {
            return BatchResult.failed(new CappedAnswerException.ForAddress(copyOf(capped.result())));
        }
        return kept.result().map(result -> BatchResult.found(copyOf(result))).orElse(kept);
    }

    // An entry's outcome: its answer, or the capped answer's error, as a failing address's is.
    private static BatchResult entryOf(Result result) {
        return result.capReached().orElse(false)
                ? BatchResult.failed(new CappedAnswerException.ForAddress(result))
                : BatchResult.found(result);
    }

    private static Map<Key, BatchResult> failedChunk(List<Key> chunk, InternetDataException error) {
        Map<Key, BatchResult> out = new HashMap<>();
        for (Key key : chunk) {
            out.put(key, BatchResult.failed(error));
        }
        return out;
    }

    // An address as sent, and the user agent sent with it, null for none.
    private record Key(String ip, String agent) {}

    // An empty user agent is none, as the API reads `user_agent=`. A lone surrogate, which only a
    // caller's own code can hold, has no UTF-8: it goes as U+FFFD rather than fail the call.
    private static String agentOf(String agent) {
        if (agent == null || agent.isEmpty()) {
            return null;
        }
        return LONE_SURROGATE.matcher(agent).replaceAll("\uFFFD");
    }

    // The spec gives only the address lookup, myIp and the batch a user agent, so a call that takes
    // none refuses one rather than drop it unsent; an empty one is none.
    private static void refuseAgent(LookupOptions options, String call) {
        if (agentOf(options.userAgentOrNull()) != null) {
            throw new InternetDataException(ErrorKind.BAD_REQUEST,
                    call + " takes no user agent: only an address lookup, myIp and a batch send one");
        }
    }

    private static HttpClient defaultHttpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                // DatabaseApi.downloadUrl reads the Location off a 302 rather than following it.
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    // How long a cached answer lives: the client's TTL, but a minute at most for one whose
    // cap_reached is true. That answer holds only until the quota resets or the plan changes, so a
    // whole TTL would keep serving it after either; it stays cached for that minute, so a busy
    // address does not go to the API on every repeat. An answer that replaces another takes its own
    // life, and reading one never extends it.
    private static final class AnswerLife implements Expiry<Key, Result> {
        private final long ttl;

        AnswerLife(long ttl) {
            this.ttl = ttl;
        }

        private long lifeOf(Result result) {
            boolean reduced = result.capReached().orElse(false);
            return reduced ? Math.min(ttl, REDUCED_LIFE.toNanos()) : ttl;
        }

        @Override
        public long expireAfterCreate(Key key, Result result, long now) {
            return lifeOf(result);
        }

        @Override
        public long expireAfterUpdate(Key key, Result result, long now, long remaining) {
            return lifeOf(result);
        }

        @Override
        public long expireAfterRead(Key key, Result result, long now, long remaining) {
            return remaining;
        }
    }

    // A duration in nanoseconds, the largest one for a duration too long to count in them.
    private static long nanosOf(Duration d) {
        try {
            return d.toNanos();
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }

    private static ThreadFactory daemonThreads() {
        AtomicLong seq = new AtomicLong();
        return runnable -> {
            Thread t = new Thread(runnable, "internetdata-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }

    /** Settings for a {@link InternetData} client. Every one of them has a working default. */
    public static final class Builder {
        private String apiKey;
        private String baseUrl = DEFAULT_BASE_URL;
        private boolean cacheEnabled = true;
        private long cacheSize = 10_000;
        private Duration cacheTtl = Duration.ofHours(1);
        private Ticker cacheTicker = Ticker.systemTicker();
        private int concurrency = 8;
        private int retries = 2;
        private Duration requestTimeout = Duration.ofSeconds(30);
        private HttpClient httpClient;
        private Executor executor;

        private Builder() {}

        /**
         * Your API key, from the console at https://app.internetdata.io, where a free one needs no
         * card. A batch needs a key on a paid plan; the database endpoints want a key carrying the
         * {@code db.download} scope. The key is trimmed, and one of blanks alone is no key.
         *
         * @throws IllegalArgumentException for a key holding a control character or a character
         *     outside ASCII, which no call could send.
         */
        public Builder apiKey(String apiKey) {
            this.apiKey = apiKeyOf(apiKey);
            return this;
        }

        /**
         * Where the API is served. Default {@value InternetData#DEFAULT_BASE_URL}.
         *
         * <p>An http or https URL with a host: anything else is refused here, where a call would
         * otherwise fail with the JDK's own error. So is an {@code @} past the host, which a password
         * holding a raw {@code /}, {@code ?} or {@code #} leaves there, the host read short.
         *
         * <p>A trailing slash is dropped. Every path this client appends begins with one, and a
         * doubled slash is a different path to the server: production answers it with a redirect,
         * which this client does not follow, so every call would fail.
         *
         * <p>The database endpoints answer on the API's host as on the apex, so
         * {@code https://internetdata.io} still works for them; the lookups need the API's host.
         */
        public Builder baseUrl(String baseUrl) {
            Objects.requireNonNull(baseUrl, "baseUrl");
            this.baseUrl = absolute(baseUrl.replaceAll("/+$", ""));
            return this;
        }

        // The JDK's client takes an absolute http or https URI with a host, and says so only when a
        // request is built, so "api.internetdata.io" built a client whose every call threw the JDK's
        // own IllegalArgumentException. The value is left out of the message: a URL may carry a login.
        private static String absolute(String baseUrl) {
            URI uri;
            try {
                uri = new URI(baseUrl);
            } catch (URISyntaxException e) {
                // Its message quotes the whole text, so it is not kept as the cause.
                throw new IllegalArgumentException("baseUrl is not a URL: " + e.getReason());
            }
            String scheme = uri.getScheme();
            boolean web = scheme != null && (scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"));
            if (!web || uri.getHost() == null) {
                throw new IllegalArgumentException(
                        "baseUrl must be an http or https URL with a host, such as " + DEFAULT_BASE_URL);
            }
            if (holdsSplitLogin(uri)) {
                throw new IllegalArgumentException("baseUrl holds an @ past its host: in a password write /, ? "
                        + "and # as %2F, %3F and %23, and in a path write @ as %40");
            }
            // The JDK accepts one, and fails only once a request is sent.
            if (uri.getPort() > 0xffff) {
                throw new IllegalArgumentException("baseUrl's port is past 65535");
            }
            return baseUrl;
        }

        // A password holding a raw /, ? or # ends the host early: https://alice:123/456@host names the
        // host alice and port 123, and the key would go there. An @ past the host is taken only where it
        // opens a later path segment that could name no host, as in /v1/@edge.
        private static boolean holdsSplitLogin(URI uri) {
            String rest = uri.getRawQuery() + " " + uri.getRawFragment();
            if (rest.indexOf('@') >= 0) {
                return true;
            }
            // Split on the slashes, the first segment is at 1: the path is empty or begins with one.
            String[] segments = uri.getRawPath().split("/", -1);
            for (int i = 1; i < segments.length; i++) {
                int at = segments[i].lastIndexOf('@');
                if (at >= 0 && (i == 1 || at > 0 || segments[i].indexOf('.') >= 0 || segments[i].indexOf(':') >= 0)) {
                    return true;
                }
            }
            return false;
        }

        /** Pass {@code false} to disable caching. */
        public Builder cacheEnabled(boolean cacheEnabled) {
            this.cacheEnabled = cacheEnabled;
            return this;
        }

        /**
         * Maximum number of addresses held. Default 10000.
         *
         * @throws IllegalArgumentException for a size below 1. A cache that holds nothing is turned
         *     off with {@link #cacheEnabled}, and a negative size is no size at all.
         */
        public Builder cacheSize(long cacheSize) {
            if (cacheSize < 1) {
                throw new IllegalArgumentException("cacheSize must be at least 1");
            }
            this.cacheSize = cacheSize;
            return this;
        }

        /**
         * How long an answer stays fresh. Default 1 hour. An answer whose {@code cap_reached} is
         * true (none is today) is kept a minute at most, or this long when it is shorter. Each
         * lookup that finds it cached raises again.
         *
         * @throws IllegalArgumentException for a TTL under one millisecond, zero and a negative
         *     duration included: an answer that old is gone before a repeat can ask for it, so the
         *     client would cache nothing. Turn the cache off with {@link #cacheEnabled} instead.
         */
        public Builder cacheTtl(Duration cacheTtl) {
            Objects.requireNonNull(cacheTtl, "cacheTtl");
            if (cacheTtl.compareTo(MIN_CACHE_TTL) < 0) {
                throw new IllegalArgumentException("cacheTtl must be at least 1 millisecond");
            }
            this.cacheTtl = cacheTtl;
            return this;
        }

        // The cache's clock, for a test to move.
        Builder cacheTicker(Ticker cacheTicker) {
            this.cacheTicker = Objects.requireNonNull(cacheTicker, "cacheTicker");
            return this;
        }

        /** Concurrent batch requests, one a chunk of the batch, during a batch. Default 8. */
        public Builder concurrency(int concurrency) {
            if (concurrency < 1) {
                throw new IllegalArgumentException("concurrency must be at least 1");
            }
            this.concurrency = concurrency;
            return this;
        }

        /** Retry attempts for a transient failure. Default 2. */
        public Builder retries(int retries) {
            if (retries < 0) {
                throw new IllegalArgumentException("retries cannot be negative");
            }
            this.retries = retries;
            return this;
        }

        /**
         * How long one attempt at a call may take, response body included, before it is abandoned
         * as a retryable {@link ErrorKind#NETWORK} failure. Default 30 seconds.
         *
         * <p>Per ATTEMPT, so a call that is retried can take longer in total. Overridable per call
         * with {@link LookupOptions#requestTimeout} and {@link OauthOptions#requestTimeout}. A
         * database transfer is not bounded by it.
         *
         * @throws IllegalArgumentException for zero, a negative duration, or one too long to count
         *     in nanoseconds (about 292 years). Accepted, each would fail EVERY call rather than
         *     bound it, and the same holds for the per-call timeouts.
         */
        public Builder requestTimeout(Duration requestTimeout) {
            this.requestTimeout = positive(requestTimeout, "requestTimeout");
            return this;
        }

        /**
         * Use a specific {@link HttpClient}, for a proxy, a custom SSL context or a test double.
         *
         * <p>It must NOT follow redirects, or {@link DatabaseApi#downloadUrl} will fetch the whole
         * database instead of returning its link. API calls go through its {@code sendAsync}, which
         * is how {@link #requestTimeout} holds even where the client itself ignores a request's
         * timeout.
         */
        public Builder httpClient(HttpClient httpClient) {
            this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
            return this;
        }

        /**
         * Where batch and async work runs. Defaults to a cached pool of daemon threads, held to the
         * configured concurrency by the client's own limiter; on Java 21 and up,
         * {@code Executors.newVirtualThreadPerTaskExecutor()} is a good substitute. The client will
         * not shut down an executor it did not create.
         */
        public Builder executor(Executor executor) {
            this.executor = Objects.requireNonNull(executor, "executor");
            return this;
        }

        public InternetData build() {
            return new InternetData(this);
        }
    }

    /**
     * Hands the generated client one already-built {@link HttpClient}.
     *
     * <p>{@code ApiClient} only accepts a {@link HttpClient.Builder} and calls {@code build()} once
     * per generated API class, so a real builder would produce a second client, with its own
     * selector thread and connection pool, for every API added here.
     */
    private static final class FixedHttpClientBuilder implements HttpClient.Builder {
        private final HttpClient client;

        FixedHttpClientBuilder(HttpClient client) {
            this.client = client;
        }

        @Override
        public HttpClient build() {
            return client;
        }

        @Override
        public HttpClient.Builder cookieHandler(CookieHandler cookieHandler) {
            return this;
        }

        @Override
        public HttpClient.Builder connectTimeout(Duration duration) {
            return this;
        }

        @Override
        public HttpClient.Builder sslContext(SSLContext sslContext) {
            return this;
        }

        @Override
        public HttpClient.Builder sslParameters(SSLParameters sslParameters) {
            return this;
        }

        @Override
        public HttpClient.Builder executor(Executor executor) {
            return this;
        }

        @Override
        public HttpClient.Builder followRedirects(HttpClient.Redirect policy) {
            return this;
        }

        @Override
        public HttpClient.Builder version(HttpClient.Version version) {
            return this;
        }

        @Override
        public HttpClient.Builder priority(int priority) {
            return this;
        }

        @Override
        public HttpClient.Builder proxy(ProxySelector proxySelector) {
            return this;
        }

        @Override
        public HttpClient.Builder authenticator(Authenticator authenticator) {
            return this;
        }
    }
}
