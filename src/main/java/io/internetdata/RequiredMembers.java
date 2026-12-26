package io.internetdata;

import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.DeserializationConfig;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.deser.BeanDeserializerBase;
import com.fasterxml.jackson.databind.deser.BeanDeserializerModifier;
import com.fasterxml.jackson.databind.deser.SettableBeanProperty;
import com.fasterxml.jackson.databind.deser.std.DelegatingDeserializer;
import com.fasterxml.jackson.databind.introspect.BeanPropertyDefinition;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.type.LogicalType;

import io.internetdata.model.AbuseContact;
import io.internetdata.model.Asn;
import io.internetdata.model.AsnHostedDomains;
import io.internetdata.model.AsnLookupResponse;
import io.internetdata.model.AsnPrefix;
import io.internetdata.model.BatchLookupError;
import io.internetdata.model.BatchLookupResponse;
import io.internetdata.model.BitTorrentDetail;
import io.internetdata.model.BotDetail;
import io.internetdata.model.ClassDetail;
import io.internetdata.model.CohostedDomains;
import io.internetdata.model.Company;
import io.internetdata.model.Database;
import io.internetdata.model.DatabaseChecksums;
import io.internetdata.model.DatabaseChecksumsResponse;
import io.internetdata.model.DatabaseList;
import io.internetdata.model.DatabaseMetadata;
import io.internetdata.model.DatabaseMetadataColumn;
import io.internetdata.model.DatabaseVersion;
import io.internetdata.model.DisposableDetail;
import io.internetdata.model.DnsAddressRecord;
import io.internetdata.model.DnsCnameRecord;
import io.internetdata.model.DnsMxRecord;
import io.internetdata.model.DnsNsRecord;
import io.internetdata.model.DnsResolverDetail;
import io.internetdata.model.DomainBacklinks;
import io.internetdata.model.DomainCompany;
import io.internetdata.model.DomainDns;
import io.internetdata.model.DomainHost;
import io.internetdata.model.DomainIpRange;
import io.internetdata.model.DomainIpRanges;
import io.internetdata.model.DomainIpRangesDomain;
import io.internetdata.model.DomainLookupResponse;
import io.internetdata.model.DomainRedirects;
import io.internetdata.model.DomainReverseIp;
import io.internetdata.model.DomainReverseMx;
import io.internetdata.model.DomainReverseNs;
import io.internetdata.model.DomainWeb;
import io.internetdata.model.DomainWebLinks;
import io.internetdata.model.Download;
import io.internetdata.model.DownloadList;
import io.internetdata.model.Entitlement;
import io.internetdata.model.EntitlementApikey;
import io.internetdata.model.EntitlementPlan;
import io.internetdata.model.EntitlementUsage;
import io.internetdata.model.HostedDomains;
import io.internetdata.model.IspproxyDetail;
import io.internetdata.model.Location;
import io.internetdata.model.LookupResponse;
import io.internetdata.model.PlaceDetail;
import io.internetdata.model.ProxyDetail;
import io.internetdata.model.PubproxyDetail;
import io.internetdata.model.ReverseAsn;
import io.internetdata.model.ReverseIp;
import io.internetdata.model.Rwhois;
import io.internetdata.model.SmtpDetail;
import io.internetdata.model.SshDetail;
import io.internetdata.model.UserAgentVerdict;
import io.internetdata.model.WebDetail;
import io.internetdata.model.Whois;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Refuses an answer without a member it must carry, or with a member of the wrong type, or holding
 * one the spec does not allow. In a lookup answer that is any member sent as null but a place's
 * latitude and longitude.
 *
 * <p>The generator starts every list member at an empty list and every other member at null, so
 * {@code {}} decoded as an empty catalog or no downloads (2.4.4, measured 2026-10-13), and an entry
 * without its members as a model of nulls (2.4.5, measured 2026-10-14); once decoded, the absence
 * could not be seen. Each member is checked on the tree before the generated model is built, so a
 * body without one, or with one null or holding a null, fails to decode, which {@link Wire} makes a
 * retried {@link ErrorKind#SERVER_ERROR} carrying the status. Jackson's own coercions are turned off for the
 * same reason: it read {@code "3"} as the number 3 and {@code 3} as the string "3" (2.5.0, measured
 * 2026-10-18).
 *
 * <p>Through 2.6.1 an optional list or map holding a null, a sample row that is no object, a
 * checksum answer without its {@code id} or {@code format}, and a {@code license_type} outside its
 * enum, which the generated nullable enum reads as null, all came back as answers (measured
 * 2026-10-26).
 *
 * <p>A batch is the exception, since an entry it cannot read is that address's failure alone: such
 * an entry is dropped from the chunk before it is built, and the client reports the address as one
 * the answer did not include.
 */
final class RequiredMembers extends BeanDeserializerModifier {
    /**
     * By the generated model that carries them: each schema's {@code required} list less the members
     * it marks nullable, which a test holds to the models' own {@code @Nonnull} fields. An envelope
     * needs only the member its call returns.
     */
    static final Map<Class<?>, List<String>> MEMBERS = Map.ofEntries(
            Map.entry(LookupResponse.class, List.of("ip", "is_bogon", "is_tor", "is_relay", "is_anycast",
                    "tor", "relay", "location", "asn", "hostname")),
            Map.entry(WebDetail.class, List.of("port", "tls_ok", "session_ok", "status_code", "server", "location",
                    "title", "cert_subject_cn", "cert_subject_o", "cert_issuer_dn", "cert_browser_trusted",
                    "tls_version", "first_seen", "last_seen")),
            Map.entry(Location.class, List.of("continent", "continent_name", "country", "country_name", "timezone",
                    "currency_code", "currency_name", "currency_symbol", "flag_emoji", "flag_unicode")),
            Map.entry(Asn.class, List.of("asn", "name", "domain", "prefix", "country", "rpki_status")),
            Map.entry(UserAgentVerdict.class, List.of("agent", "kind", "verdict")),
            Map.entry(Company.class, List.of("name", "domain")),
            Map.entry(AbuseContact.class, List.of("email")),
            Map.entry(Whois.class, List.of("id", "name", "org", "country", "status", "source", "domain",
                    "abuse_email", "asn")),
            Map.entry(Rwhois.class, List.of("id", "name", "country", "source", "domain", "abuse_email")),
            Map.entry(ReverseIp.class, List.of("total")),
            Map.entry(HostedDomains.class, List.of("total")),
            Map.entry(ReverseAsn.class, List.of("total")),
            Map.entry(AsnHostedDomains.class, List.of("total")),
            Map.entry(AsnLookupResponse.class, List.of("asn", "name", "country", "registry", "allocated", "domain")),
            Map.entry(AsnPrefix.class, List.of("prefix", "peer_count", "rpki_status", "first_seen", "country", "size",
                    "other_origins")),
            Map.entry(DomainLookupResponse.class, List.of("domain", "is_registered", "has_a", "has_aaaa", "has_mx",
                    "has_ns", "has_cname")),
            Map.entry(DomainDns.class, List.of("a", "aaaa", "mx", "ns", "cname")),
            Map.entry(DnsAddressRecord.class, List.of("ip", "last_seen")),
            Map.entry(DnsMxRecord.class, List.of("priority", "host", "last_seen")),
            Map.entry(DnsNsRecord.class, List.of("host", "last_seen")),
            Map.entry(DnsCnameRecord.class, List.of("target", "last_seen")),
            Map.entry(DomainIpRanges.class, List.of("domain", "redirects_to", "total", "ipv4", "ranges")),
            Map.entry(DomainIpRangesDomain.class, List.of("domain", "total", "ipv4")),
            Map.entry(DomainIpRange.class, List.of("range", "name", "country")),
            Map.entry(DomainHost.class, List.of("ip", "asn")),
            Map.entry(DomainReverseIp.class, List.of("ip", "total", "domains")),
            Map.entry(CohostedDomains.class, List.of("ip", "total", "domains")),
            Map.entry(DomainReverseNs.class, List.of("total", "domains")),
            Map.entry(DomainReverseMx.class, List.of("total", "domains")),
            Map.entry(DomainCompany.class, List.of("name", "domain", "type", "country")),
            Map.entry(DomainWeb.class, List.of("url", "title", "description", "last_seen", "links")),
            Map.entry(DomainWebLinks.class, List.of("total", "hosts")),
            Map.entry(DomainRedirects.class, List.of("total", "domains")),
            Map.entry(DomainBacklinks.class, List.of("total", "domains")),
            Map.entry(Entitlement.class, List.of("org_id", "apikey", "plan", "usage")),
            Map.entry(EntitlementApikey.class, List.of("id", "allowed_cidrs")),
            Map.entry(EntitlementPlan.class, List.of("key", "name", "tier")),
            Map.entry(EntitlementUsage.class, List.of("requests", "quota", "window_start", "window_end")),
            Map.entry(DatabaseList.class, List.of("databases")),
            Map.entry(DownloadList.class, List.of("downloads")),
            Map.entry(DatabaseChecksumsResponse.class, List.of("id", "format", "checksums")),
            Map.entry(Database.class, List.of("base", "name", "summary", "standing", "open", "versions")),
            Map.entry(DatabaseVersion.class, List.of("id", "version", "summary", "formats")),
            Map.entry(DatabaseMetadata.class, List.of("id", "updated", "entries", "schema", "size")),
            Map.entry(DatabaseMetadataColumn.class, List.of("name", "type")),
            Map.entry(DatabaseChecksums.class, List.of("md5", "sha1", "sha256", "sha512")),
            Map.entry(Download.class, List.of("dataset_id", "format", "outcome", "sample", "open", "created")));

    /**
     * The members an answer may leave out, by model: the spec listed each as required through
     * 2026.11.25 (the company and the abuse contact, through 2026.11.27) and no longer does, since a
     * plan that lacks one answers without it (the free plan's, for the eight flags, the AS's
     * {@code type}, the company and the abuse contact). The models mark each nullable and every
     * accessor reads one left out as absent; the decoder accepts an answer without one and still
     * refuses one that carries it as null or as the wrong type, and an object it does carry is
     * still held to its own {@link #MEMBERS}.
     */
    static final Map<Class<?>, List<String>> PLAN_MEMBERS = Map.of(
            LookupResponse.class, List.of("is_bot", "is_carrier", "is_satellite", "is_ssh", "is_smtp", "is_web",
                    "is_dns_resolver", "is_bittorrent", "company", "abuse"),
            Asn.class, List.of("type"));

    /** The only members of a lookup answer the spec allows a null in, by model. */
    static final Map<Class<?>, Set<String>> NULLABLE = Map.of(PlaceDetail.class, Set.of("latitude", "longitude"));

    // Every model a lookup answer is made of, read off the models themselves, so one a re-pin adds is
    // held to the same rule.
    private static final Set<Class<?>> LOOKUP_MODELS =
            modelsOf(LookupResponse.class, AsnLookupResponse.class, DomainLookupResponse.class);

    /**
     * The lookup answers, whose optional lists and maps a plan leaves out, and a domain's IP ranges,
     * whose {@code domains} an answer may leave out. The generator starts each at an empty one, so a
     * member left out would read as present and empty, the absent versus false mistake for a list:
     * read without it, each stays absent.
     */
    static final Set<Class<?>> ANSWERS = Set.of(LookupResponse.class, AsnLookupResponse.class,
            DomainLookupResponse.class, DomainIpRanges.class);

    /**
     * The days an answer hands back as the served string, by model, each of which must be RFC 3339's
     * full-date on a real day. The spec types them {@code format: date} from 2026.11.23, and
     * {@code scripts/keep_types.py} keeps each a {@code String}, so no date reader sees them; a test
     * holds this table to that script's list.
     */
    static final Map<Class<?>, Set<String>> DAYS = Map.ofEntries(
            Map.entry(ClassDetail.class, Set.of("last_seen")),
            Map.entry(ProxyDetail.class, Set.of("first_seen", "last_seen")),
            Map.entry(IspproxyDetail.class, Set.of("first_seen", "last_seen")),
            Map.entry(PubproxyDetail.class, Set.of("last_seen")),
            Map.entry(BotDetail.class, Set.of("first_seen", "last_seen")),
            Map.entry(SshDetail.class, Set.of("first_seen", "last_seen")),
            Map.entry(SmtpDetail.class, Set.of("first_seen", "last_seen")),
            Map.entry(WebDetail.class, Set.of("first_seen", "last_seen")),
            Map.entry(DnsResolverDetail.class, Set.of("first_seen", "last_seen")),
            Map.entry(BitTorrentDetail.class, Set.of("first_seen", "last_seen")),
            Map.entry(AsnPrefix.class, Set.of("first_seen")),
            Map.entry(DnsAddressRecord.class, Set.of("last_seen")),
            Map.entry(DnsMxRecord.class, Set.of("last_seen")),
            Map.entry(DnsNsRecord.class, Set.of("last_seen")),
            Map.entry(DnsCnameRecord.class, Set.of("last_seen")),
            Map.entry(DisposableDetail.class, Set.of("first_seen", "last_seen")));

    /** The members whose entries the spec types as objects, by model, which no generated type checks. */
    static final Map<Class<?>, String> OBJECT_ROWS = Map.of(DatabaseMetadata.class, "sample");

    /**
     * The mapper every answer is read with: no scalar read from another JSON type, dates read as RFC
     * 3339 alone, and this module.
     */
    static ObjectMapper configure(ObjectMapper mapper) {
        for (LogicalType type : List.of(LogicalType.Integer, LogicalType.Float, LogicalType.Boolean)) {
            mapper.coercionConfigFor(type).setCoercion(CoercionInputShape.String, CoercionAction.Fail);
            // An empty string is its own shape, and Jackson reads it as null: a place's point of "" would
            // come back as an unknown one rather than as the wrong type it is.
            mapper.coercionConfigFor(type).setCoercion(CoercionInputShape.EmptyString, CoercionAction.Fail);
        }
        mapper.coercionConfigFor(LogicalType.Integer).setCoercion(CoercionInputShape.Float, CoercionAction.Fail);
        mapper.coercionConfigFor(LogicalType.Boolean).setCoercion(CoercionInputShape.Integer, CoercionAction.Fail);
        for (CoercionInputShape shape : List.of(CoercionInputShape.Integer, CoercionInputShape.Float,
                CoercionInputShape.Boolean)) {
            mapper.coercionConfigFor(LogicalType.Textual).setCoercion(shape, CoercionAction.Fail);
        }
        // Jackson stops after the first value, so an answer followed by anything but whitespace would read
        // as that answer.
        mapper.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        SimpleModule module = new SimpleModule("internetdata-required-members");
        module.setDeserializerModifier(new RequiredMembers());
        return mapper.registerModule(Rfc3339.module()).registerModule(module);
    }

    @Override
    public JsonDeserializer<?> modifyDeserializer(DeserializationConfig config, BeanDescription description,
            JsonDeserializer<?> deserializer) {
        if (description.getBeanClass() == BatchLookupResponse.class) {
            return new Batch(deserializer);
        }
        Class<?> model = description.getBeanClass();
        if (!model.getPackageName().equals(Database.class.getPackageName()) || isVocabulary(model)) {
            return deserializer;
        }
        // A map's values are checked like a list's entries; a model's members are its own
        // deserializer's to check. A vocabulary (a tier, a standing, a format) is any string, as
        // served, and the textual coercions configure() turns off refuse any other JSON type.
        Set<String> lists = new HashSet<>();
        Set<String> maps = new HashSet<>();
        for (BeanPropertyDefinition property : description.findProperties()) {
            Class<?> type = property.getRawPrimaryType();
            if (Map.class.isAssignableFrom(type)) {
                maps.add(property.getName());
            } else if (Collection.class.isAssignableFrom(type)) {
                lists.add(property.getName());
            }
        }
        List<String> members = MEMBERS.getOrDefault(model, List.of());
        // Read as a member left out, "vpn": null or a location's "city": null would be an answer.
        Set<String> notNull = new HashSet<>(PLAN_MEMBERS.getOrDefault(model, List.of()));
        if (LOOKUP_MODELS.contains(model)) {
            for (BeanPropertyDefinition property : description.findProperties()) {
                notNull.add(property.getName());
            }
            notNull.removeAll(NULLABLE.getOrDefault(model, Set.of()));
        }
        Set<String> leftOut = new HashSet<>();
        if (ANSWERS.contains(model)) {
            leftOut.addAll(lists);
            leftOut.addAll(maps);
            leftOut.removeAll(members);
        }
        return new Requiring(deserializer, members, Set.copyOf(notNull), Set.copyOf(lists), Set.copyOf(maps),
                OBJECT_ROWS.get(model), Set.copyOf(leftOut), DAYS.getOrDefault(model, Set.of()));
    }

    private static Set<Class<?>> modelsOf(Class<?>... answers) {
        Set<Class<?>> models = new HashSet<>();
        List<Type> pending = new ArrayList<>(List.of(answers));
        while (!pending.isEmpty()) {
            Type type = pending.remove(pending.size() - 1);
            if (type instanceof ParameterizedType generic) {
                pending.addAll(List.of(generic.getActualTypeArguments()));
            } else if (type instanceof Class<?> model && model.getPackageName().equals(answers[0].getPackageName())
                    && !isVocabulary(model) && models.add(model)) {
                for (Field field : model.getDeclaredFields()) {
                    if (!Modifier.isStatic(field.getModifiers())) {
                        pending.add(field.getGenericType());
                    }
                }
            }
        }
        return models;
    }

    /**
     * A generated vocabulary (a tier, a standing, a format) is read from a string, not an object: the
     * class {@code scripts/open_enums.py} makes of an enum, written as its {@code @JsonValue}.
     */
    static boolean isVocabulary(Class<?> type) {
        for (java.lang.reflect.Method method : type.getMethods()) {
            if (method.isAnnotationPresent(JsonValue.class)) {
                return true;
            }
        }
        return false;
    }

    private static final class Requiring extends DelegatingDeserializer {
        private final List<String> members;
        private final Set<String> notNull;
        private final Set<String> lists;
        private final Set<String> maps;
        private final String objectRows;
        private final Set<String> leftOut;
        private final Set<String> days;

        Requiring(JsonDeserializer<?> delegate, List<String> members, Set<String> notNull, Set<String> lists,
                Set<String> maps, String objectRows, Set<String> leftOut, Set<String> days) {
            super(delegate);
            this.members = members;
            this.notNull = notNull;
            this.lists = lists;
            this.maps = maps;
            this.objectRows = objectRows;
            this.leftOut = leftOut;
            this.days = days;
        }

        @Override
        protected JsonDeserializer<?> newDelegatingInstance(JsonDeserializer<?> delegate) {
            return new Requiring(delegate, members, notNull, lists, maps, objectRows, leftOut, days);
        }

        @Override
        public Object deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            JsonNode tree = context.readTree(parser);
            if (!tree.isObject()) {
                return context.reportInputMismatch(this, "the answer is not an object");
            }
            for (String member : members) {
                JsonNode value = tree.get(member);
                if (value == null || value.isNull()) {
                    return context.reportInputMismatch(this, "the answer has no %s", member);
                }
            }
            for (String member : notNull) {
                if (tree.has(member) && tree.get(member).isNull()) {
                    return context.reportInputMismatch(this, "the answer's %s is null", member);
                }
            }
            // Any other JSON type is the String coercions' to refuse.
            for (String day : days) {
                JsonNode value = tree.get(day);
                if (value != null && value.isTextual() && Rfc3339.date(value.textValue()) == null) {
                    return context.reportInputMismatch(this, "the answer's %s is not an RFC 3339 date", day);
                }
            }
            for (Map.Entry<String, JsonNode> member : tree.properties()) {
                String name = member.getKey();
                JsonNode value = member.getValue();
                if ((lists.contains(name) || maps.contains(name)) && holdsNull(value, maps.contains(name))) {
                    return context.reportInputMismatch(this, "the answer's %s holds a null", name);
                }
                if (name.equals(objectRows) && !rowsAreObjects(value)) {
                    return context.reportInputMismatch(this, "the answer's %s holds a row that is not an object", name);
                }
            }
            Object model;
            try (JsonParser read = tree.traverse(parser.getCodec())) {
                read.nextToken();
                model = _delegatee.deserialize(read, context);
            }
            for (String member : leftOut) {
                if (!tree.has(member)) {
                    SettableBeanProperty property = ((BeanDeserializerBase) _delegatee).findProperty(member);
                    property.set(model, null);
                }
            }
            return model;
        }

        private static boolean holdsNull(JsonNode value, boolean map) {
            if (!value.isArray() && !(map && value.isObject())) {
                return false;
            }
            for (JsonNode entry : value) {
                if (entry.isNull() || holdsNull(entry, false)) {
                    return true;
                }
            }
            return false;
        }

        // A map of lists, as the sample's rows keyed by format; any other shape is the generated
        // type's to refuse.
        private static boolean rowsAreObjects(JsonNode value) {
            for (JsonNode rows : value) {
                for (JsonNode row : rows) {
                    if (!row.isObject()) {
                        return false;
                    }
                }
            }
            return true;
        }
    }

    /**
     * A batch chunk: an object holding {@code results} or {@code errors}, or the chunk fails whole.
     * Each entry is read on its own, and one that does not read is left out.
     */
    private static final class Batch extends DelegatingDeserializer {
        Batch(JsonDeserializer<?> delegate) {
            super(delegate);
        }

        @Override
        protected JsonDeserializer<?> newDelegatingInstance(JsonDeserializer<?> delegate) {
            return new Batch(delegate);
        }

        @Override
        public Object deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            JsonNode tree = context.readTree(parser);
            if (!tree.isObject() || !(tree.path("results").isObject() || tree.path("errors").isObject())) {
                return context.reportInputMismatch(this, "the batch answer holds neither results nor errors");
            }
            ObjectNode chunk = (ObjectNode) tree;
            ObjectMapper mapper = (ObjectMapper) parser.getCodec();
            drop(chunk, "results", mapper, LookupResponse.class);
            drop(chunk, "errors", mapper, BatchLookupError.class);
            try (JsonParser read = chunk.traverse(parser.getCodec())) {
                read.nextToken();
                return _delegatee.deserialize(read, context);
            }
        }

        private static void drop(ObjectNode chunk, String member, ObjectMapper mapper, Class<?> type) {
            JsonNode entries = chunk.get(member);
            if (entries == null || !entries.isObject()) {
                chunk.remove(member);
                return;
            }
            List<String> unreadable = new ArrayList<>();
            for (Map.Entry<String, JsonNode> entry : entries.properties()) {
                if (!readable(entry.getValue(), mapper, type)) {
                    unreadable.add(entry.getKey());
                }
            }
            ((ObjectNode) entries).remove(unreadable);
        }

        private static boolean readable(JsonNode entry, ObjectMapper mapper, Class<?> type) {
            if (!entry.isObject()) {
                return false;
            }
            if (type != LookupResponse.class
                    && !(entry.path("status").isInt() && entry.path("error").isTextual())) {
                return false;
            }
            try {
                mapper.treeToValue(entry, type);
                return true;
            } catch (IOException e) {
                return false;
            }
        }
    }
}
