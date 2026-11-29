package io.internetdata;

import io.internetdata.model.CohostedDomains;
import io.internetdata.model.DisposableDetail;
import io.internetdata.model.DomainBacklinks;
import io.internetdata.model.DomainDns;
import io.internetdata.model.DomainHost;
import io.internetdata.model.DomainIpRanges;
import io.internetdata.model.DomainLookupResponse;
import io.internetdata.model.DomainRedirects;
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
     * resolves to none. On a paid plan.
     */
    public Optional<List<DomainHost>> hosting() {
        return Optional.ofNullable(raw.getHosting());
    }

    /** The other registered domains on its first IPv4 address, how many and the 10 most popular. On a paid plan. */
    public Optional<CohostedDomains> cohostedDomains() {
        return Optional.ofNullable(raw.getCohostedDomains());
    }

    /** The IP ranges of the organization behind the domain. On a paid plan. */
    public Optional<DomainIpRanges> ipRanges() {
        return Optional.ofNullable(raw.getIpRanges());
    }

    /** Detail for {@link #isDisposable()}, present and empty when it is false. On a paid plan. */
    public Optional<DisposableDetail> disposable() {
        return Optional.ofNullable(raw.getDisposable());
    }

    /** What the crawl last read of its home page: its title, description and the hosts it links to. On a paid plan. */
    public Optional<DomainWeb> web() {
        return Optional.ofNullable(raw.getWeb());
    }

    /** The registered domains whose home page redirects to it, how many and the 10 most popular. On a paid plan. */
    public Optional<DomainRedirects> redirects() {
        return Optional.ofNullable(raw.getRedirects());
    }

    /** The registered domains whose home page links to it, how many and the 10 most popular. On a paid plan. */
    public Optional<DomainBacklinks> backlinks() {
        return Optional.ofNullable(raw.getBacklinks());
    }

    /**
     * On answers to a key on the free plan only: {@code false} while its organization's full answers
     * for the UTC day last, {@code true} once the answer has the basics.
     */
    public Optional<Boolean> trialExpired() {
        return Optional.ofNullable(raw.getTrialExpired());
    }

    /**
     * On answers to a key on a paid plan only: {@code false} while the answer has every field,
     * {@code true} once its organization's overage cap is reached and the answer has the basics.
     * Lookups answered past the cap are not billed.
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
