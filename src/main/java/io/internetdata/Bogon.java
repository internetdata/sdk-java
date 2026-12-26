package io.internetdata;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The bogon predicate, standing on its own for code that has no client to hand.
 *
 * <p>{@link InternetData#isBogon(String)} is the same check reached from a client you already hold,
 * which is how the README teaches it. Java forbids a static and an instance method of the same
 * signature in one class, so the standalone form lives here.
 */
public final class Bogon {
    private Bogon() {}

    private static final Pattern LEADING_ZERO = Pattern.compile("(^|\\.)0[0-9]");

    /**
     * Whether an address is a bogon: private, loopback, link-local, documentation, multicast or
     * otherwise not routable on the public internet, including the IPv6 equivalents and the 6to4
     * and Teredo ranges that wrap them.
     *
     * <p>The API answers these from the address alone, so the client answers them itself and they
     * never cost a request. An IPv6 address with its zone ({@code fe80::1%eth0}) is judged without
     * it. Anything that does not parse as an address is not a bogon.
     */
    public static boolean isBogon(String ip) {
        if (ip == null) {
            return false;
        }
        String carried = unmapped(withoutZone(ip));
        // What still has a colon is IPv6, the IPv4-compatible ::a.b.c.d included, which stays
        // inside ::/96.
        if (carried.indexOf(':') >= 0) {
            BigInteger a = parseV6(carried);
            return a != null && contains(V6, a);
        }
        BigInteger a = parseV4(carried);
        return a != null && contains(V4, a);
    }

    /**
     * Whether a string is an address a lookup can ask about: IPv4 with no leading zero, which the API
     * refuses, or any spelling of IPv6, its zone aside.
     */
    static boolean isAddress(String ip) {
        if (ip == null) {
            return false;
        }
        if (ip.indexOf(':') >= 0) {
            return parseV6(withoutZone(ip)) != null;
        }
        return parseV4(ip) != null && !LEADING_ZERO.matcher(ip).find();
    }

    // An IPv6 address's zone (RFC 4007), the "%eth0" of "fe80::1%eth0", names an interface on the
    // host that wrote it and is no part of the address. Cut off the text: InetAddress would look the
    // interface up.
    private static String withoutZone(String ip) {
        int zone = ip.indexOf('%');
        boolean zoned = zone >= 0 && zone < ip.length() - 1 && ip.lastIndexOf(':', zone) >= 0;
        return zoned ? ip.substring(0, zone) : ip;
    }

    /**
     * The IPv4 address an IPv4-mapped IPv6 address ({@code ::ffff:a.b.c.d}, in any spelling)
     * carries, and any other string as given.
     *
     * <p>A server listening on {@code ::} sees every IPv4 visitor in that form, which read whole is
     * inside {@code ::ffff:0:0/96}, so judging it whole would answer every such visitor locally as a
     * bogon. {@code ::a.b.c.d} is IPv4-compatible rather than mapped, and stays IPv6.
     */
    static String unmapped(String ip) {
        if (ip == null || ip.indexOf(':') < 0) {
            return ip;
        }
        BigInteger a = parseV6(ip);
        if (a == null || !a.shiftRight(32).equals(MAPPED_PREFIX)) {
            return ip;
        }
        int v4 = a.intValue();
        return (v4 >>> 24) + "." + ((v4 >>> 16) & 0xff) + "." + ((v4 >>> 8) & 0xff) + "." + (v4 & 0xff);
    }

    /**
     * An IPv6 address as one text, whatever its spelling, and any other string as given.
     *
     * <p>{@code 2606:4700:4700:0:0:0:0:1111} and {@code 2606:4700:4700::1111} are one address, which
     * the cache and the shared requests would otherwise count as two. The text is RFC 5952's:
     * lowercase, no leading zeros, and the first longest run of two or more zero groups as {@code ::},
     * which {@code InetAddress.getHostAddress} never writes.
     */
    static String canonical(String ip) {
        if (ip == null || ip.indexOf(':') < 0) {
            return ip;
        }
        BigInteger a = parseV6(ip);
        // parseV6 also reads a "::" that stands for no group, which no address spells.
        if (a == null || (ip.contains("::") && groupsSpelled(ip) > 7)) {
            return ip;
        }
        int[] group = new int[8];
        for (int i = 0; i < 8; i++) {
            group[i] = a.shiftRight(16 * (7 - i)).intValue() & 0xffff;
        }
        int runAt = -1;
        int runLength = 1;
        for (int i = 0; i < 8; i++) {
            if (group[i] != 0) {
                continue;
            }
            int end = i;
            while (end < 8 && group[end] == 0) {
                end++;
            }
            if (end - i > runLength) {
                runAt = i;
                runLength = end - i;
            }
            i = end;
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (i == runAt) {
                out.append("::");
                i += runLength - 1;
                continue;
            }
            if (out.length() > 0 && out.charAt(out.length() - 1) != ':') {
                out.append(':');
            }
            out.append(Integer.toHexString(group[i]));
        }
        return out.toString();
    }

    // The groups a text writes out, a trailing IPv4 address being two.
    private static int groupsSpelled(String ip) {
        int groups = 0;
        for (String field : splitFields(ip)) {
            groups += field.indexOf('.') >= 0 ? 2 : 1;
        }
        return groups;
    }

    private static boolean contains(List<Range> ranges, BigInteger addr) {
        for (Range r : ranges) {
            if (addr.and(r.mask).equals(r.network)) {
                return true;
            }
        }
        return false;
    }

    // The 96 bits above an IPv4-mapped address's IPv4 half: 80 zeros, then ffff.
    private static final BigInteger MAPPED_PREFIX = BigInteger.valueOf(0xffff);

    // The canonical CIDRs, parsed once when this class is first used rather than on every call.
    private static final List<Range> V4 = parseRanges(Bogons.V4, 32, false);
    private static final List<Range> V6 = parseRanges(Bogons.V6, 128, true);

    private static final class Range {
        final BigInteger network;
        final BigInteger mask;

        Range(BigInteger network, BigInteger mask) {
            this.network = network;
            this.mask = mask;
        }
    }

    private static List<Range> parseRanges(List<String> cidrs, int width, boolean v6) {
        List<Range> out = new ArrayList<>(cidrs.size());
        for (String cidr : cidrs) {
            int slash = cidr.indexOf('/');
            int bits = Integer.parseInt(cidr.substring(slash + 1));
            BigInteger mask = BigInteger.ONE.shiftLeft(width)
                    .subtract(BigInteger.ONE)
                    .shiftLeft(width - bits)
                    .and(BigInteger.ONE.shiftLeft(width).subtract(BigInteger.ONE));
            String net = cidr.substring(0, slash);
            BigInteger addr = v6 ? parseV6(net) : parseV4(net);
            out.add(new Range(addr.and(mask), mask));
        }
        return List.copyOf(out);
    }

    private static BigInteger parseV4(String ip) {
        String[] parts = ip.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        BigInteger n = BigInteger.ZERO;
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) {
                return null;
            }
            int octet = 0;
            for (int i = 0; i < part.length(); i++) {
                char c = part.charAt(i);
                if (c < '0' || c > '9') {
                    return null;
                }
                octet = octet * 10 + (c - '0');
            }
            if (octet > 255) {
                return null;
            }
            n = n.shiftLeft(8).or(BigInteger.valueOf(octet));
        }
        return n;
    }

    // Handles the `::` run and a trailing IPv4 literal (::ffff:1.2.3.4), which several of the
    // canonical ranges use.
    private static BigInteger parseV6(String ip) {
        // A colon at either end belongs to a "::" or to nothing: ":1::2" and "1:2:3:4:5:6:7:8:" are
        // no address, though the field split below drops the empty field they leave.
        if ((ip.startsWith(":") && !ip.startsWith("::")) || (ip.endsWith(":") && !ip.endsWith("::"))) {
            return null;
        }
        String a = ip;
        int lastColon = a.lastIndexOf(':');
        if (lastColon >= 0 && a.indexOf('.', lastColon) >= 0) {
            BigInteger tail = parseV4(a.substring(lastColon + 1));
            if (tail == null) {
                return null;
            }
            a = a.substring(0, lastColon + 1)
                    + String.format("%04x:%04x", tail.shiftRight(16).intValue(), tail.intValue() & 0xffff);
        }

        int run = a.indexOf("::");
        List<String> field;
        if (run < 0) {
            field = splitFields(a);
            if (field.size() != 8) {
                return null;
            }
        } else {
            if (a.indexOf("::", run + 1) >= 0) {
                return null;
            }
            List<String> head = splitFields(a.substring(0, run));
            List<String> tail = splitFields(a.substring(run + 2));
            int fill = 8 - head.size() - tail.size();
            if (fill < 0) {
                return null;
            }
            field = new ArrayList<>(8);
            field.addAll(head);
            for (int i = 0; i < fill; i++) {
                field.add("0");
            }
            field.addAll(tail);
        }

        BigInteger n = BigInteger.ZERO;
        for (String group : field) {
            if (group.isEmpty() || group.length() > 4) {
                return null;
            }
            int value = 0;
            for (int i = 0; i < group.length(); i++) {
                // ASCII only: Character.digit also reads another script's digits and fullwidth letters.
                char c = group.charAt(i);
                int digit = c >= '0' && c <= '9' ? c - '0'
                        : c >= 'a' && c <= 'f' ? c - 'a' + 10
                        : c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
                if (digit < 0) {
                    return null;
                }
                value = (value << 4) | digit;
            }
            n = n.shiftLeft(16).or(BigInteger.valueOf(value));
        }
        return n;
    }

    private static List<String> splitFields(String s) {
        List<String> out = new ArrayList<>(8);
        for (String part : s.split(":", -1)) {
            if (!part.isEmpty()) {
                out.add(part);
            }
        }
        return out;
    }
}
