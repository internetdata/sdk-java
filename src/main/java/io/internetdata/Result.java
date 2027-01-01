package io.internetdata;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.internetdata.model.AbuseContact;
import io.internetdata.model.Asn;
import io.internetdata.model.BitTorrentDetail;
import io.internetdata.model.BotDetail;
import io.internetdata.model.CarrierDetail;
import io.internetdata.model.ClassDetail;
import io.internetdata.model.Company;
import io.internetdata.model.DnsResolverDetail;
import io.internetdata.model.HostedDomains;
import io.internetdata.model.IspproxyDetail;
import io.internetdata.model.Location;
import io.internetdata.model.LookupResponse;
import io.internetdata.model.PlaceDetail;
import io.internetdata.model.ProxyDetail;
import io.internetdata.model.PubproxyDetail;
import io.internetdata.model.ReverseIp;
import io.internetdata.model.Rwhois;
import io.internetdata.model.SatelliteDetail;
import io.internetdata.model.SmtpDetail;
import io.internetdata.model.SshDetail;
import io.internetdata.model.UserAgentVerdict;
import io.internetdata.model.WebDetail;
import io.internetdata.model.Whois;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * What an address lookup answers.
 *
 * <p>An <b>empty</b> {@code Optional} is a member your plan does not include. It never means "we
 * could not check", so empty and {@code false} are genuinely different answers: empty is "not in
 * your plan", {@code false} is "checked, and no". Call {@code orElse(false)} on the Optional
 * for the common case where you only care whether the address is flagged. A member every plan
 * answers is returned as it is. The eight flags past {@link #isAnycast()}, {@link #company()} and
 * {@link #abuse()} are Optionals too, empty where the answer leaves them out, and a nested member
 * the answer leaves out, such as {@code asn().getType()}, reads null.
 *
 * <p>An answer with {@link #capReached()} true (none is today) is never handed back by a lookup: it
 * raises {@link CappedAnswerException.ForAddress}, whose {@code result()} is this class.
 *
 * <p>A detail object that is present but empty means the flag above it is false, as an empty
 * {@link #web()} does. A populated one always carries every one of its keys. Inside the objects
 * every plan answers, a member your plan leaves out, such as {@code location.city}, reads as null,
 * never as an empty string, zero or false.
 */
public final class Result {
    private final LookupResponse raw;

    private Result(LookupResponse raw) {
        this.raw = raw;
    }

    static Result of(LookupResponse body) {
        return new Result(body);
    }

    // What a cache hands out: the answer's objects are mutable, so a caller changing one in the cached
    // answer itself would change every later caller's. Written out and read back by the client's own
    // mapper, the way it was first read: what was left out stays absent, and a coordinate of 10.0 does
    // not come back as 1E+1, as it does through convertValue's tree.
    Result copy(ObjectMapper mapper) {
        try {
            return new Result(mapper.readValue(mapper.writeValueAsBytes(raw), LookupResponse.class));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * The answer a bogon gets, in the shape the API answers one on a paid plan: every flag present
     * and false, every detail object present and empty, the shared objects with every field empty,
     * and {@code is_bogon} true.
     *
     * <p>Note this is deliberately the WIDEST shape regardless of your plan, so do not infer which
     * fields your plan includes from a bogon answer.
     */
    @SuppressWarnings("deprecation") // hostedDomains is served beside reverseIp until the next major version
    static Result bogon(String ip) {
        LookupResponse r = new LookupResponse()
                .ip(ip)
                .isBogon(true)
                .isVpn(false)
                .isTor(false)
                .isRelay(false)
                .isResproxy(false)
                .isDcproxy(false)
                .isMobproxy(false)
                .isIspproxy(false)
                .isPubproxy(false)
                .isHosting(false)
                .isCdn(false)
                .isBot(false)
                .isAnycast(false)
                .isCarrier(false)
                .isSatellite(false)
                .isSsh(false)
                .isSmtp(false)
                .isWeb(false)
                .isDnsResolver(false)
                .isBittorrent(false)
                .isPlace(false)
                .vpn(new ClassDetail())
                .tor(new ClassDetail())
                .relay(new ClassDetail())
                .resproxy(new ProxyDetail())
                .dcproxy(new ProxyDetail())
                .mobproxy(new ProxyDetail())
                .ispproxy(new IspproxyDetail())
                .pubproxy(new PubproxyDetail())
                .hosting(new ClassDetail())
                .cdn(new ClassDetail())
                .bot(new BotDetail())
                .carrier(new CarrierDetail())
                .satellite(new SatelliteDetail())
                .ssh(new SshDetail())
                .smtp(new SmtpDetail())
                .web(new ArrayList<>())
                .dnsResolver(new DnsResolverDetail())
                .bittorrent(new BitTorrentDetail())
                .place(new PlaceDetail())
                .location(new Location()
                        .continent("")
                        .continentName("")
                        .country("")
                        .countryName("")
                        .timezone("")
                        .currencyCode("")
                        .currencyName("")
                        .currencySymbol("")
                        .flagEmoji("")
                        .flagUnicode("")
                        .region("")
                        .regionCode("")
                        .city("")
                        .postalCode("")
                        .latitude(BigDecimal.ZERO)
                        .longitude(BigDecimal.ZERO)
                        .accuracyRadius(0)
                        .geonameId("")
                        .dmaCode("")
                        .lastChanged(""))
                .asn(new Asn().asn(0L).name("").domain("").type("").prefix("").country("").rpkiStatus(""))
                .company(new Company().name("").domain("").type("").country(""))
                .hostname("")
                .abuse(new AbuseContact()
                        .email("")
                        .name("")
                        .phone("")
                        .address("")
                        .country("")
                        .network("")
                        .validated(false)
                        .unvalidatedSince(""))
                .whois(new Whois()
                        .id("")
                        .name("")
                        .org("")
                        .country("")
                        .status("")
                        .source("")
                        .domain("")
                        .abuseEmail("")
                        .asn(0L))
                .rwhois(new Rwhois().id("").name("").country("").source("").domain("").abuseEmail(""))
                .reverseIp(new ReverseIp().total(0).domains(new ArrayList<>()))
                .hostedDomains(new HostedDomains().total(0).domains(new ArrayList<>()));
        return new Result(r);
    }

    /** The address that was looked up, as parsed: {@code ::ffff:a.b.c.d} answers as {@code a.b.c.d}. */
    public String ip() {
        return raw.getIp();
    }

    /**
     * Whether the address is reserved space: private, loopback, documentation and the like. The
     * client answers these itself, without a request.
     */
    public boolean isBogon() {
        return Boolean.TRUE.equals(raw.getIsBogon());
    }

    /** In VPN IP: a VPN service's server. On a paid plan. */
    public Optional<Boolean> isVpn() {
        return Optional.ofNullable(raw.getIsVpn());
    }

    /** In Tor IP: a Tor node. Every plan includes this. */
    public boolean isTor() {
        return Boolean.TRUE.equals(raw.getIsTor());
    }

    /** In Relay IP: an anonymizing relay such as iCloud Private Relay. Every plan includes this. */
    public boolean isRelay() {
        return Boolean.TRUE.equals(raw.getIsRelay());
    }

    public Optional<Boolean> isResproxy() {
        return Optional.ofNullable(raw.getIsResproxy());
    }

    public Optional<Boolean> isDcproxy() {
        return Optional.ofNullable(raw.getIsDcproxy());
    }

    public Optional<Boolean> isMobproxy() {
        return Optional.ofNullable(raw.getIsMobproxy());
    }

    /**
     * Whether the address is an ISP proxy: a proxy server in a datacenter, on address space an
     * internet service provider registers or announces. On a paid plan.
     */
    public Optional<Boolean> isIspproxy() {
        return Optional.ofNullable(raw.getIsIspproxy());
    }

    /**
     * Whether the address is in Public Proxy IP's 90-day window: a public proxy listens here, or its
     * traffic left from here. On a paid plan.
     */
    public Optional<Boolean> isPubproxy() {
        return Optional.ofNullable(raw.getIsPubproxy());
    }

    public Optional<Boolean> isHosting() {
        return Optional.ofNullable(raw.getIsHosting());
    }

    public Optional<Boolean> isCdn() {
        return Optional.ofNullable(raw.getIsCdn());
    }

    /**
     * In Bot IP: an automated client's address, such as a search engine's or an AI company's
     * crawler, an uptime monitor, an internet scanner or a webhook sender. On a paid plan, empty
     * where the answer leaves it out; {@link #bot()} says whose.
     */
    public Optional<Boolean> isBot() {
        return Optional.ofNullable(raw.getIsBot());
    }

    public boolean isAnycast() {
        return Boolean.TRUE.equals(raw.getIsAnycast());
    }

    /**
     * In Carrier IP: a mobile carrier's address space. On a paid plan, empty where the answer
     * leaves it out.
     */
    public Optional<Boolean> isCarrier() {
        return Optional.ofNullable(raw.getIsCarrier());
    }

    /**
     * In Satellite IP: a satellite operator's address space. On a paid plan, empty where the
     * answer leaves it out.
     */
    public Optional<Boolean> isSatellite() {
        return Optional.ofNullable(raw.getIsSatellite());
    }

    /**
     * In SSH IP: an SSH server answered here. On a paid plan, empty where the answer leaves it
     * out.
     */
    public Optional<Boolean> isSsh() {
        return Optional.ofNullable(raw.getIsSsh());
    }

    /**
     * In SMTP IP: a mail server answered here. On a paid plan, empty where the answer leaves it
     * out.
     */
    public Optional<Boolean> isSmtp() {
        return Optional.ofNullable(raw.getIsSmtp());
    }

    /**
     * In Web IP: a web server answered here on port 80 or 443. On a paid plan, empty where the
     * answer leaves it out.
     */
    public Optional<Boolean> isWeb() {
        return Optional.ofNullable(raw.getIsWeb());
    }

    /**
     * A DNS server answered here. It may answer only for its own domains. For an open resolver,
     * both {@code getRecursionAvailable()} and {@code getAnswerCorrect()} in {@link #dnsResolver()}
     * are true. On a paid plan, empty where the answer leaves it out.
     */
    public Optional<Boolean> isDnsResolver() {
        return Optional.ofNullable(raw.getIsDnsResolver());
    }

    /**
     * In BitTorrent IP: a BitTorrent client was seen here in the last 90 days. On a paid plan,
     * empty where the answer leaves it out.
     */
    public Optional<Boolean> isBittorrent() {
        return Optional.ofNullable(raw.getIsBittorrent());
    }

    /**
     * In IP Place: the address's range serves a place, such as an airport, a hotel or a campus. On a
     * paid plan, empty where the answer leaves it out.
     */
    public Optional<Boolean> isPlace() {
        return Optional.ofNullable(raw.getIsPlace());
    }

    public Optional<ClassDetail> vpn() {
        return Optional.ofNullable(raw.getVpn());
    }

    public ClassDetail tor() {
        return raw.getTor();
    }

    public ClassDetail relay() {
        return raw.getRelay();
    }

    public Optional<ProxyDetail> resproxy() {
        return Optional.ofNullable(raw.getResproxy());
    }

    public Optional<ProxyDetail> dcproxy() {
        return Optional.ofNullable(raw.getDcproxy());
    }

    public Optional<ProxyDetail> mobproxy() {
        return Optional.ofNullable(raw.getMobproxy());
    }

    /** Detail for {@link #isIspproxy()}: empty when it is false. On a paid plan that includes it. */
    public Optional<IspproxyDetail> ispproxy() {
        return Optional.ofNullable(raw.getIspproxy());
    }

    /**
     * Detail for {@link #isPubproxy()}: which end of a proxy the address is, its protocols, and how
     * many ports and proxies it counts at each end.
     */
    public Optional<PubproxyDetail> pubproxy() {
        return Optional.ofNullable(raw.getPubproxy());
    }

    public Optional<ClassDetail> hosting() {
        return Optional.ofNullable(raw.getHosting());
    }

    public Optional<ClassDetail> cdn() {
        return Optional.ofNullable(raw.getCdn());
    }

    /**
     * Whose bot uses the address, what it does and whether its operator vouches for the address:
     * empty, every member left out, when {@link #isBot()} is false. On a paid plan.
     */
    public Optional<BotDetail> bot() {
        return Optional.ofNullable(raw.getBot());
    }

    public Optional<CarrierDetail> carrier() {
        return Optional.ofNullable(raw.getCarrier());
    }

    public Optional<SatelliteDetail> satellite() {
        return Optional.ofNullable(raw.getSatellite());
    }

    public Optional<SshDetail> ssh() {
        return Optional.ofNullable(raw.getSsh());
    }

    public Optional<SmtpDetail> smtp() {
        return Optional.ofNullable(raw.getSmtp());
    }

    /** A row per port a web server answered on, lowest first, and empty when {@link #isWeb()} is false. */
    public Optional<List<WebDetail>> web() {
        return Optional.ofNullable(raw.getWeb());
    }

    public Optional<DnsResolverDetail> dnsResolver() {
        return Optional.ofNullable(raw.getDnsResolver());
    }

    public Optional<BitTorrentDetail> bittorrent() {
        return Optional.ofNullable(raw.getBittorrent());
    }

    /**
     * Detail for {@link #isPlace()}: empty when it is false. Otherwise the place's category, name,
     * brand, city, region, country, IATA code and confidence, and its latitude and longitude, as exact
     * as {@code coord_precision} says and each {@code null} for a place that moves, never 0. On a paid
     * plan that includes it.
     */
    public Optional<PlaceDetail> place() {
        return Optional.ofNullable(raw.getPlace());
    }

    /**
     * Where the address is, on every answer. The country and its details are on every plan, an empty
     * string where not known; the city, region, coordinates and the rest are null where your plan
     * leaves them out.
     */
    public Location location() {
        return raw.getLocation();
    }

    /** The AS announcing the address, on every answer: 0 where none does. */
    public Asn asn() {
        return raw.getAsn();
    }

    /**
     * The organization the address is assigned to. On a paid plan that includes it; empty for an
     * answer without it.
     */
    public Optional<Company> company() {
        return Optional.ofNullable(raw.getCompany());
    }

    /** The name the address's reverse DNS record points to, empty when it has none. */
    public String hostname() {
        return raw.getHostname();
    }

    /**
     * Where to report abuse from the address. On a paid plan that includes it; empty for an answer
     * without it.
     */
    public Optional<AbuseContact> abuse() {
        return Optional.ofNullable(raw.getAbuse());
    }

    public Optional<Whois> whois() {
        return Optional.ofNullable(raw.getWhois());
    }

    public Optional<Rwhois> rwhois() {
        return Optional.ofNullable(raw.getRwhois());
    }

    /**
     * How many registered domains resolve to the address, and the 10 most popular. On a paid plan that
     * includes it.
     */
    public Optional<ReverseIp> reverseIp() {
        return Optional.ofNullable(raw.getReverseIp());
    }

    /**
     * {@link #reverseIp()} under its name before 2026-12-02, the same object, served beside it until the
     * next major version.
     *
     * @deprecated use {@link #reverseIp()}
     */
    @Deprecated
    public Optional<HostedDomains> hostedDomains() {
        return Optional.ofNullable(raw.getHostedDomains());
    }

    /**
     * The agent a user agent sent with the lookup names, what kind of client it says it is, and
     * whether this address bears it out ({@code verified}, {@code spoofed}, {@code unverifiable} or
     * {@code not_bot}). Only on an answer from a paid plan that includes it, to a lookup that sent one
     * with {@link LookupOptions#userAgent(String)}; empty on a bogon, which is answered locally.
     */
    public Optional<UserAgentVerdict> userAgent() {
        return Optional.ofNullable(raw.getUserAgent());
    }

    /**
     * On every answer, {@code false}: a key past its organization's quota, or a paid key's overage
     * cap, is refused with a 429 rather than answered, and the member stays for the clients that
     * read it. A lookup raises {@link CappedAnswerException} for a {@code true}, so this would
     * read {@code true} only on {@code result()} of that error.
     */
    public Optional<Boolean> capReached() {
        return Optional.ofNullable(raw.getCapReached());
    }

    /**
     * The response exactly as it came off the wire, with its original names.
     *
     * <p>For a bogon this is synthesized locally rather than served.
     */
    public LookupResponse raw() {
        return raw;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Result)) {
            return false;
        }
        return Objects.equals(raw, ((Result) other).raw);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(raw);
    }

    @Override
    public String toString() {
        return "Result{ip=" + ip() + ", isVpn=" + isVpn() + ", isBogon=" + isBogon() + "}";
    }
}
