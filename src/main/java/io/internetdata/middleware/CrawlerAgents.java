package io.internetdata.middleware;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.Ticker;
import io.internetdata.Bogon;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The crawler agents each public address was looked up with. Only a crawler's agent is sent, and an
 * address claiming more than {@link Core#MAX_AGENTS_PER_ADDRESS} of them in an hour sends none past
 * those, so a visitor inventing an agent per request spends at most that many lookups.
 */
final class CrawlerAgents {
    /** How long an address's agents are remembered, from its first one: the client's default TTL. */
    static final Duration REMEMBERED = Duration.ofHours(1);

    // The most of an agent the API reads, in bytes of UTF-8.
    private static final int AGENT_BYTES = 1024;

    // One weight budget for both bounds: an address weighs ENTRY_WEIGHT plus its agents' characters,
    // so the cache holds at most 10,000 addresses, and fewer once their agents are long.
    private static final int ENTRY_WEIGHT = 400;
    private static final long MAX_WEIGHT = 10_000L * ENTRY_WEIGHT;

    // A dotted quad, or hex digits, colons and dots with a colon ahead of any dot: InetAddress reads
    // either as a literal or refuses it, and never asks a name server about it.
    private static final String OCTET = "(25[0-5]|2[0-4][0-9]|[01]?[0-9]?[0-9])";
    private static final Pattern LITERAL = Pattern.compile(
            "(" + OCTET + "\\.){3}" + OCTET + "|[0-9A-Fa-f]*:[0-9A-Fa-f:.]*");
    // 0000:0000:0000:0000:0000:ffff:255.255.255.255
    private static final int LONGEST_LITERAL = 45;

    /** What a request's agent comes to: the agent the lookup sends, null past the address's bound. */
    record Claim(String agent) {}

    private final Cache<String, List<String>> seen;

    CrawlerAgents() {
        this(Ticker.systemTicker());
    }

    CrawlerAgents(Ticker ticker) {
        this.seen = Caffeine.newBuilder()
                .maximumWeight(MAX_WEIGHT)
                .weigher((String ip, List<String> known) -> weight(known))
                .expireAfter(fromFirst())
                .ticker(ticker)
                .build();
    }

    /**
     * This request's claim, or null when it sends no agent: its header names no crawler, or its
     * address is not a public one, which no answer could verify a crawler at.
     */
    Claim claim(String ip, String sent) {
        String header = asRead(sent);
        if (header == null || header.isEmpty() || !Core.namesCrawler(header)) {
            return null;
        }
        String address = publicAddress(ip);
        if (address == null) {
            return null;
        }
        Claim[] claim = new Claim[1];
        seen.asMap().compute(address, (key, known) -> {
            if (known == null) {
                claim[0] = new Claim(header);
                return List.of(header);
            }
            if (known.contains(header)) {
                claim[0] = new Claim(header);
                return known;
            }
            if (known.size() >= Core.MAX_AGENTS_PER_ADDRESS) {
                claim[0] = new Claim(null);
                return known;
            }
            List<String> grown = new ArrayList<>(known);
            grown.add(header);
            claim[0] = new Claim(header);
            return List.copyOf(grown);
        });
        return claim[0];
    }

    /**
     * Whether the cut took the crawler's name out of a public address's agent, which then goes unsent
     * and claims nothing, as one naming no crawler.
     */
    boolean nameCutOff(String ip, String sent) {
        String header = asRead(sent);
        return header != null && header.length() < sent.length() && !Core.namesCrawler(header)
                && Core.namesCrawler(sent) && publicAddress(ip) != null;
    }

    // What the API reads of an agent: its first AGENT_BYTES of UTF-8, cut between two characters.
    // Sent whole, a long one made a URL too long to be served, so the lookup failed and the request
    // was let through.
    private static String asRead(String agent) {
        if (agent == null) {
            return null;
        }
        int bytes = 0;
        int end = 0;
        while (end < agent.length()) {
            int point = agent.codePointAt(end);
            bytes += point < 0x80 ? 1 : point < 0x800 ? 2 : point < 0x10000 ? 3 : 4;
            if (bytes > AGENT_BYTES) {
                break;
            }
            end += Character.charCount(point);
        }
        // A lone surrogate, which only a header reader of the caller's own can return, has no UTF-8 and
        // failed the lookup with a raw exception: encoded and decoded, it is a question mark.
        return new String(agent.substring(0, end).getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }

    // The IPv4 address an IPv4-mapped one carries, which is what the lookup asks about, and any other
    // text as given.
    static String unmapped(String ip) {
        if (ip.length() > LONGEST_LITERAL || !LITERAL.matcher(ip).matches()) {
            return ip;
        }
        try {
            InetAddress address = InetAddress.getByName(ip);
            return address instanceof Inet4Address ? address.getHostAddress() : ip;
        } catch (UnknownHostException e) {
            return ip;
        }
    }

    // The one text a public address is remembered under, whatever its spelling (an IPv4-mapped one as
    // the IPv4 it carries), and null for an address that is not public and for text that is none. A
    // header a visitor writes can hold anything, of any length, and would earn a record for each.
    private static String publicAddress(String ip) {
        if (ip.length() > LONGEST_LITERAL || !LITERAL.matcher(ip).matches() || Bogon.isBogon(ip)) {
            return null;
        }
        try {
            return InetAddress.getByName(ip).getHostAddress();
        } catch (UnknownHostException e) {
            return null;
        }
    }

    private static int weight(List<String> known) {
        long chars = ENTRY_WEIGHT;
        for (String agent : known) {
            chars += agent.length();
        }
        return (int) Math.min(chars, Integer.MAX_VALUE);
    }

    // The hour runs from the address's first agent: adding one, or reading, leaves what is left.
    private static Expiry<String, List<String>> fromFirst() {
        return new Expiry<>() {
            @Override
            public long expireAfterCreate(String ip, List<String> known, long now) {
                return REMEMBERED.toNanos();
            }

            @Override
            public long expireAfterUpdate(String ip, List<String> known, long now, long left) {
                return left;
            }

            @Override
            public long expireAfterRead(String ip, List<String> known, long now, long left) {
                return left;
            }
        };
    }
}
