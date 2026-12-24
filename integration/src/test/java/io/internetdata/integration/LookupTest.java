package io.internetdata.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.internetdata.AsnResult;
import io.internetdata.BatchResult;
import io.internetdata.Bogon;
import io.internetdata.DomainResult;
import io.internetdata.ErrorKind;
import io.internetdata.InternetDataException;
import io.internetdata.Result;
import io.internetdata.integration.Staging.Answer;
import io.internetdata.integration.Staging.Probe;
import io.internetdata.model.Entitlement;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The published library's lookups, without a key against staging and production, and with the CI
 * key against staging.
 *
 * <p>Nothing here pins a field COUNT or which plan answers which member. A plan is asserted as a
 * RELATION, a keyed answer serving a superset of the keyless one, so a pricing change stays a
 * pricing change instead of arriving as a red SDK build. The CI key's organization is on the free
 * plan, which answers the basics on its quota and refuses past it, and every CI run shares that
 * quota, so the keyed tests ask as few as they can.
 */
class LookupTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("io.internetdata.integration.Staging#keylessHosts")
    void aLookupWithoutAKeyKeepsTheShape(String baseUrl) {
        Answer answer = Staging.keyless(baseUrl);

        assertFalse(answer.carriedKey(), baseUrl + ": a client without a key sent one");
        Staging.assertShape(answer);
        Staging.assertTheBasics(answer);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("io.internetdata.integration.Staging#keylessHosts")
    void myIpWithoutAKeyLooksUpTheCallingAddress(String baseUrl) {
        Probe probe = Staging.clientFor(baseUrl, "");

        Result mine = probe.client().myIp();

        assertFalse(mine.ip().isEmpty(), baseUrl + ": no address came back");
        assertEquals(Staging.membersOf(Staging.jsonBody(probe.recorder(), "/myip")), Staging.membersOf(mine.raw()),
                baseUrl + ": the answer decoded other members than were served");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("io.internetdata.integration.Staging#keylessHosts")
    void anAsAndADomainWithoutAKeyAreAnswered(String baseUrl) {
        Probe probe = Staging.clientFor(baseUrl, "");

        AsnResult asn = probe.client().lookupAsn(15169);
        DomainResult domain = probe.client().lookupDomain("example.com");

        assertEquals(15169, asn.asn());
        assertFalse(asn.name().isEmpty(), baseUrl + ": AS15169 has no name");
        assertEquals("example.com", domain.domain());
        assertEquals(Staging.membersOf(Staging.jsonBody(probe.recorder(), "/asn/15169")),
                Staging.membersOf(asn.raw()), baseUrl + ": the AS answer decoded other members than were served");
        assertEquals(Staging.membersOf(Staging.jsonBody(probe.recorder(), "/domain/example.com")),
                Staging.membersOf(domain.raw()),
                baseUrl + ": the domain answer decoded other members than were served");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("io.internetdata.integration.Staging#keylessHosts")
    void aBatchWithoutAKeyIsRefusedOnceAndItsBogonStillAnswered(String baseUrl) {
        Probe probe = Staging.clientFor(baseUrl, "");

        LinkedHashMap<String, BatchResult> got = probe.client().lookupBatch(
                // Two addresses on the wire: a keyless batch of one is answered as its lookup.
                List.of(Staging.PROBE, "8.8.8.8", "10.0.0.1"));

        assertTrue(got.get("10.0.0.1").orElseThrow().isBogon());
        InternetDataException refused = got.get(Staging.PROBE).error()
                .orElseThrow(() -> new AssertionError("a batch without a key must fail"));
        assertEquals(ErrorKind.UNAUTHORIZED, refused.kind());
        assertEquals(Optional.of(401), refused.statusCode());
        assertFalse(refused.retryable());
        assertEquals(List.of("/batch"), probe.recorder().facts().stream().map(fact -> fact.path()).toList(),
                "one request, never retried");
    }

    @Test
    void aBogonIsAnsweredWithoutTouchingTheNetwork() {
        Probe probe = Staging.clientFor(Staging.BASE_URL, "");

        Result result = probe.client().lookup("10.0.0.1");

        assertEquals(List.of(), probe.recorder().facts(), "the bogon path reached the network");
        assertTrue(result.isBogon());
        assertTrue(Bogon.isBogon("10.0.0.1"), "the standalone form must agree");
        // A bogon answers the WIDEST shape whatever the plan: every flag present and false, every
        // detail object present and empty. It is the one answer nobody should read a plan from.
        Staging.ACCESSORS.forEach((member, accessor) -> {
            if (member.equals("cap_reached")) {
                return;
            }
            Optional<?> held = accessor.apply(result);
            assertTrue(held.isPresent(), "a bogon answers every member, and " + member + " is missing");
            if (member.startsWith("is_")) {
                assertEquals(false, held.get(), "a bogon must answer " + member + " false, not empty");
            }
        });
    }

    @Test
    void aKeyReachesTheWireAndItsAnswerIsTheBasicsOrASpentQuota() {
        skipWithoutAKey();
        // Empty is a spent quota, refused as quota_exceeded and sent once, which keyed() has asserted.
        Optional<Answer> keyed = Staging.keyed();
        if (keyed.isEmpty()) {
            return;
        }
        Answer answer = keyed.get();

        assertTrue(answer.carriedKey(), "the key never reached the wire");
        Staging.assertShape(answer);
        // A free key's answer is the basics on its organization's quota, and the quota is not spent
        // while it answers: every paid member is absent and cap_reached is false.
        assertInstanceOf(Boolean.class, answer.raw().get("cap_reached"), "cap_reached is a flag");
        assertEquals(false, answer.raw().get("cap_reached"), "a quota that answers is not spent");
        assertEquals(Optional.of(false), answer.result().capReached());
        Staging.assertTheBasics(answer);
    }

    @Test
    void aKeyedAnswerServesASupersetOfTheKeylessOneAndAbsentIsNeverFalse() {
        skipWithoutAKey();
        Optional<Answer> answered = Staging.keyed();
        if (answered.isEmpty()) {
            return;
        }
        Answer keyed = answered.get();
        Answer keyless = Staging.keyless(Staging.BASE_URL);

        Set<String> served = new LinkedHashSet<>(keyed.raw().keySet());
        Set<String> free = new LinkedHashSet<>(keyless.raw().keySet());
        for (String member : free) {
            assertTrue(served.contains(member), "the key's answer drops " + member + ", which the basics serve");
        }
        boolean freePlan = "free".equals(Staging.client().myEntitlement().getPlan().getKey());
        int compared = 0;
        for (String member : served) {
            // cap_reached is on every answer to a key and on none without one, so it says nothing of the plan.
            if (free.contains(member) || member.equals("cap_reached")) {
                continue;
            }
            // The free plan answers the basics and nothing beyond them; a plan that does serves a member
            // the basics lack, which must read as empty on the keyless answer.
            assertFalse(freePlan, "the free plan's key serves " + member + ", which the basics lack");
            if (Staging.ACCESSORS.containsKey(member)) {
                assertTrue(Staging.ACCESSORS.get(member).apply(keyless.result()).isEmpty(),
                        member + " is not in the basics, so it must read as empty");
                compared++;
            }
        }
        Assumptions.assumeTrue(freePlan || compared > 0, "the key's answer serves no member the basics lack today");
    }

    @Test
    void aFreePlanKeysBatchOfTwoIsRefusedAsABadRequestOnce() {
        skipWithoutAKey();
        Assumptions.assumeTrue("free".equals(Staging.client().myEntitlement().getPlan().getKey()),
                "the CI key is not on the free plan, which alone refuses a batch of two");
        Probe probe = Staging.keyedClient();

        LinkedHashMap<String, BatchResult> got = probe.client().lookupBatch(List.of(Staging.PROBE, "8.8.8.8"));

        for (String ip : List.of(Staging.PROBE, "8.8.8.8")) {
            InternetDataException refused = got.get(ip).error()
                    .orElseThrow(() -> new AssertionError(ip + ": a free-plan key's batch of two must fail"));
            assertEquals(ErrorKind.BAD_REQUEST, refused.kind());
            assertEquals(Optional.of(402), refused.statusCode());
            assertFalse(refused.retryable());
        }
        assertEquals(List.of("/batch"), probe.recorder().facts().stream().map(fact -> fact.path()).toList(),
                "one request, never retried");
        assertTrue(probe.recorder().carriedKey(), "the key never reached the wire");
    }

    @Test
    void aKeysBatchOfOneIsAnswered() {
        skipWithoutAKey();
        Probe probe = Staging.keyedClient();

        LinkedHashMap<String, BatchResult> got = probe.client().lookupBatch(List.of(Staging.PROBE));

        // The answer, or quota_exceeded when the organization's quota is spent.
        BatchResult entry = got.get(Staging.PROBE);
        assertTrue(probe.recorder().carriedKey(), "the key never reached the wire");
        if (!entry.isSuccess()) {
            Staging.assertSpentQuota(entry.error().orElseThrow());
            return;
        }
        Result decoded = entry.orElseThrow();
        Map<String, Object> served = Staging.jsonBody(probe.recorder(), "/batch");
        Object answer = served.get("results") instanceof Map<?, ?> results ? results.get(Staging.PROBE) : null;
        assertEquals(Staging.membersOf(answer), Staging.membersOf(decoded.raw()),
                "the batch's answer decoded other members than were served");
        assertEquals(false, decoded.capReached().orElse(false), "a quota that answers is not spent");
    }

    @Test
    void myEntitlementNamesTheKeysPlanAndUsage() {
        skipWithoutAKey();
        Probe probe = Staging.keyedClient();

        Entitlement entitlement = probe.client().myEntitlement();

        assertTrue(probe.recorder().carriedKey(), "the key never reached the wire");
        assertFalse(entitlement.getPlan().getKey().isEmpty(), "the plan has no key");
        assertTrue(entitlement.getUsage().getWindowEnd().isAfter(entitlement.getUsage().getWindowStart()),
                "the quota window ends before it starts");
        System.out.println("CI key: plan " + entitlement.getPlan().getKey() + ", "
                + entitlement.getUsage().getRequests() + " of " + entitlement.getUsage().getQuota() + " this window");
    }

    private static void skipWithoutAKey() {
        Assumptions.assumeTrue(Staging.skipReason() == null, Staging::skipReason);
    }
}
