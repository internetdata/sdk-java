package io.internetdata;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.internetdata.middleware.Condition;
import io.internetdata.middleware.Core;
import io.internetdata.middleware.Options;
import io.internetdata.model.UserAgentVerdict;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** The terms a block condition can hold: what an answer can be compared with, or a refusal naming it. */
class ConditionTermsTest {
    private static final String IP = "146.70.116.130";

    @Test
    void aValueTheModelsNameIsComparedAsTheApiServesIt() {
        Result spoofed = answered("\"user_agent\": {\"agent\": \"Googlebot\", \"kind\": \"crawler\", "
                + "\"verdict\": \"spoofed\"}");
        for (Object want : List.of(UserAgentVerdict.VerdictEnum.SPOOFED,
                List.of(UserAgentVerdict.VerdictEnum.VERIFIED, UserAgentVerdict.VerdictEnum.SPOOFED))) {
            List<Map<String, Object>> condition = List.of(Map.of("user_agent", Map.of("verdict", want)));
            assertDoesNotThrow(() -> Condition.validate(condition), String.valueOf(want));
            assertTrue(Condition.matches(condition, spoofed), String.valueOf(want));
        }
        assertFalse(Condition.matches(
                List.of(Map.of("user_agent", Map.of("verdict", UserAgentVerdict.VerdictEnum.VERIFIED))), spoofed));
    }

    @Test
    void aTermNothingCanBeComparedWithIsRefusedByItsPath() {
        for (Object want : List.of(new String[] {"mullvad"}, new StringBuilder("mullvad"), Thread.State.NEW,
                'm', Double.NaN, List.of("nordvpn", new int[] {1}))) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> new Core<>(new Options<String>().apiKey("k")
                            .blockCondition(Map.of("vpn", Map.of("provider", want))), request -> request),
                    String.valueOf(want));
            assertTrue(e.getMessage().startsWith("internetdata: block condition vpn.provider "), e.getMessage());
        }
    }

    // A null or a false in an any-of list names nothing, as a member set to one does.
    @Test
    void anAnyOfEntryThatNamesNothingIsIgnored() {
        Result at = answered("\"is_vpn\": false");
        assertFalse(Condition.matches(List.of(Map.of("is_vpn", Arrays.asList(null, false, true))), at));
        assertTrue(Condition.matches(
                List.of(Map.of("location", Map.of("country", Arrays.asList(null, "at")))), at));
        assertFalse(Condition.matches(
                List.of(Map.of("location", Map.of("country", Arrays.asList(null, "se")))), at));
    }

    @Test
    void anUnsetTimeoutOrConditionIsTheDefault() {
        assertDoesNotThrow(() -> new Core<>(new Options<String>().apiKey("k").timeout(null)
                .blockCondition((Map<String, Object>) null), request -> request));
        assertFalse(new Core<>(new Options<String>().apiKey("k").blockCondition((Map<String, Object>) null),
                request -> request).isBlocking());
        try (InternetData client = InternetData.builder().httpClient(StubHttpClient.of(Map.of())).build()) {
            assertDoesNotThrow(() -> new Core<>(new Options<String>().client(client).timeout(null),
                    request -> request).evaluate("10.0.0.1"));
        }
    }

    @Test
    void isBogonIsATermLikeAnyOther() {
        List<Map<String, Object>> condition = List.of(Map.of("is_bogon", true));
        try (InternetData client = InternetData.builder().httpClient(StubHttpClient.of(Map.of())).build()) {
            assertTrue(Condition.matches(condition, client.lookup("10.0.0.1")));
        }
        Result served = answered("\"is_vpn\": false");
        assertFalse(Condition.matches(condition, served));
        assertEquals(List.of(), Condition.missingMembers(condition, served));
    }

    // Each alternative of an any-of is walked, since any of them may name a member the others do not. An
    // object served empty is a false flag's, so nothing inside one is missing.
    @Test
    void aPlanGapIsFoundInAnyAlternative() {
        Result served = answered("\"is_vpn\": true, \"vpn\": {\"provider\": \"mullvad\"}");
        assertEquals(List.of("location.city", "vpn.confidence"), Condition.missingMembers(List.of(Map.of(
                "location", List.of(Map.of("country", "SE"), Map.of("city", "Vienna")),
                "vpn", List.of(Map.of("provider", "nordvpn"), Map.of("confidence", "high")))), served)
                .stream().sorted().toList());

        Result nothing = answered("\"is_vpn\": false, \"vpn\": {}, \"pubproxy\": {}");
        assertEquals(List.of(), Condition.missingMembers(List.of(Map.of(
                "vpn", List.of(Map.of("confidence", "high")),
                "pubproxy", List.of(Map.of("provider", "x")))), nothing));
    }

    private static Result answered(String members) {
        StubHttpClient http = StubHttpClient.of(Map.of(IP,
                StubHttpClient.Route.ok(StubHttpClient.answer(IP, members))));
        try (InternetData client = InternetData.builder().httpClient(http).build()) {
            return client.lookup(IP);
        }
    }
}
