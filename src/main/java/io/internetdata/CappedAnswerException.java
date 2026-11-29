package io.internetdata;

/**
 * An answer with {@code cap_reached} true: the organization's lookups with every field are used up
 * (a free key's for the UTC day, a paid key's quota or overage cap), so the API answered with the
 * basics. It is {@link ErrorKind#QUOTA_EXCEEDED}, never retried, with status 200, and carries the
 * answer as {@code result()}, typed as the call's own answer, so a {@code catch} still has the
 * basics. No client option turns it off.
 *
 * <p>An address lookup, {@code myIp} with a key and a batch entry carry a {@link ForAddress}, an AS
 * lookup a {@link ForAsn} and a domain lookup a {@link ForDomain}, each fresh or from the cache. A
 * bogon and an answer without a key never raise: neither carries the flag.
 */
public abstract class CappedAnswerException extends InternetDataException {
    private static final long serialVersionUID = 1L;

    /** What the error says, naming no figure and no plan. */
    public static final String MESSAGE =
            "this organization's lookups with every field are used up; this answer has the basics";

    private CappedAnswerException() {
        super(ErrorKind.QUOTA_EXCEEDED, MESSAGE, 200, null, null);
    }

    /** The capped answer to an address lookup, {@code myIp} or a batch entry. */
    public static final class ForAddress extends CappedAnswerException {
        private static final long serialVersionUID = 1L;

        private final transient Result result;

        ForAddress(Result result) {
            this.result = result;
        }

        /** The answer, with the basics. */
        public Result result() {
            return result;
        }
    }

    /** The capped answer to an AS lookup. */
    public static final class ForAsn extends CappedAnswerException {
        private static final long serialVersionUID = 1L;

        private final transient AsnResult result;

        ForAsn(AsnResult result) {
            this.result = result;
        }

        /** The answer, with the basics. */
        public AsnResult result() {
            return result;
        }
    }

    /** The capped answer to a domain lookup. */
    public static final class ForDomain extends CappedAnswerException {
        private static final long serialVersionUID = 1L;

        private final transient DomainResult result;

        ForDomain(DomainResult result) {
            this.result = result;
        }

        /** The answer, with the basics. */
        public DomainResult result() {
            return result;
        }
    }

    // The raise, for an answer that must be checked on its way out: fresh, or from the cache.
    static Result check(Result result) {
        if (result.capReached().orElse(false)) {
            throw new ForAddress(result);
        }
        return result;
    }

    static AsnResult check(AsnResult result) {
        if (result.capReached().orElse(false)) {
            throw new ForAsn(result);
        }
        return result;
    }

    static DomainResult check(DomainResult result) {
        if (result.capReached().orElse(false)) {
            throw new ForDomain(result);
        }
        return result;
    }
}
