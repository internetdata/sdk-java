package io.internetdata;

import io.internetdata.model.CohostedDomains;
import io.internetdata.model.DisposableDetail;
import io.internetdata.model.DomainBacklinks;
import io.internetdata.model.DomainCompany;
import io.internetdata.model.DomainDns;
import io.internetdata.model.DomainHost;
import io.internetdata.model.DomainIpRanges;
import io.internetdata.model.DomainLookupResponse;
import io.internetdata.model.DomainRedirects;
import io.internetdata.model.DomainReverseIp;
import io.internetdata.model.DomainReverseMx;
import io.internetdata.model.DomainReverseNs;
import io.internetdata.model.DomainWeb;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * What a domain lookup answers.
 *
 * <p>An <b>empty</b> {@code Optional} is a member your plan does not include, never "we could not
 * check", so empty and {@code false} are different answers. A member every plan answers is returned
 * as it is.
 */
public final class DomainResult {
    private final DomainLookupResponse raw;

    private DomainResult(DomainLookupResponse raw) {
        this.raw = raw;
    }

    static DomainResult of(DomainLookupResponse body) {
        return new DomainResult(body);
    }

    /** The domain, lowercase and in punycode. */
    public String domain() {
        return raw.getDomain();
    }

    /** In Domain List: a registered domain. */
    public boolean isRegistered() {
        return Boolean.TRUE.equals(raw.getIsRegistered());
    }

    /** In Disposable Domain. On a paid plan. */
    public Optional<Boolean> isDisposable() {
        return Optional.ofNullable(raw.getIsDisposable());
    }

    public boolean hasA() {
        return Boolean.TRUE.equals(raw.getHasA());
    }

    public boolean hasAaaa() {
        return Boolean.TRUE.equals(raw.getHasAaaa());
    }

    public boolean hasMx() {
        return Boolean.TRUE.equals(raw.getHasMx());
    }

    public boolean hasNs() {
        return Boolean.TRUE.equals(raw.getHasNs());
    }

    public boolean hasCname() {
        return Boolean.TRUE.equals(raw.getHasCname());
    }

    /** The records themselves. On a paid plan. */
    public Optional<DomainDns> dns() {
        return Optional.ofNullable(raw.getDns());
    }

    /**
     * The network announcing each address in {@code dns.a} and then {@code dns.aaaa}, empty where it
     * resolves to none. On a paid plan that includes it.
     */
    public Optional<List<DomainHost>> hosting() {
        return Optional.ofNullable(raw.getHosting());
    }

    /**
     * The other registered domains on its first IPv4 address, how many and the 10 most popular. On a paid
     * plan that includes it.
     */
    public Optional<DomainReverseIp> reverseIp() {
        return Optional.ofNullable(raw.getReverseIp());
    }

    /**
     * {@link #reverseIp()} under its name before 2026-12-02, the same object, served beside it until the
     * next major version.
     *
     * @deprecated use {@link #reverseIp()}
     */
    @Deprecated
    public Optional<CohostedDomains> cohostedDomains() {
        return Optional.ofNullable(raw.getCohostedDomains());
    }

    /**
     * The other registered domains naming it their nameserver, how many and the 10 most popular. On a
     * paid plan that includes it.
     */
    public Optional<DomainReverseNs> reverseNs() {
        return Optional.ofNullable(raw.getReverseNs());
    }

    /**
     * The other registered domains naming it their mail server, how many and the 10 most popular. On a
     * paid plan that includes it.
     */
    public Optional<DomainReverseMx> reverseMx() {
        return Optional.ofNullable(raw.getReverseMx());
    }

    /**
     * The company IP Company names by the domain, else by its registrable domain, each field an empty
     * string where it names none. On a paid plan that includes it.
     */
    public Optional<DomainCompany> company() {
        return Optional.ofNullable(raw.getCompany());
    }

    /**
     * The IP ranges of the organization behind the domain. {@code getDomains()} holds each of its
     * domains they are listed under, and a range's {@code getDomain()} the one it is listed under;
     * each is null when the answer does not carry it. On a paid plan that includes it.
     */
    public Optional<DomainIpRanges> ipRanges() {
        return Optional.ofNullable(raw.getIpRanges());
    }

    /** Detail for {@link #isDisposable()}, present and empty when it is false. On a paid plan. */
    public Optional<DisposableDetail> disposable() {
        return Optional.ofNullable(raw.getDisposable());
    }

    /**
     * What the crawl last read of its home page: its title, description and the hosts it links to. On a
     * paid plan that includes it.
     */
    public Optional<DomainWeb> web() {
        return Optional.ofNullable(raw.getWeb());
    }

    /**
     * The registered domains whose home page redirects to it, how many and the 10 most popular. On a
     * paid plan that includes it.
     */
    public Optional<DomainRedirects> redirects() {
        return Optional.ofNullable(raw.getRedirects());
    }

    /**
     * The registered domains whose home page links to it, how many and the 10 most popular. On a paid
     * plan that includes it.
     */
    public Optional<DomainBacklinks> backlinks() {
        return Optional.ofNullable(raw.getBacklinks());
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

    /** The response exactly as it came off the wire, with its original names. */
    public DomainLookupResponse raw() {
        return raw;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof DomainResult)) {
            return false;
        }
        return Objects.equals(raw, ((DomainResult) other).raw);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(raw);
    }

    @Override
    public String toString() {
        return "DomainResult{domain=" + domain() + ", isRegistered=" + isRegistered() + "}";
    }
}
