package io.internetdata;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.benmanes.caffeine.cache.Cache;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.internetdata.middleware.Condition;
import io.internetdata.middleware.Core;
import io.internetdata.middleware.Lookup;
import io.internetdata.middleware.Options;
import io.internetdata.model.UserAgentVerdict;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The middleware's {@code allowBots}: a crawler's agent sent with the lookup, at most four an
 * address, and a verified crawler let through. Every request comes from a public peer, since a
 * bogon peer is answered locally and would pass every case vacuously. Each case asserts the agent
 * that reached the origin, since a stub answering a fixed verdict proves nothing about what was sent.
 */
class AllowBotsTest {
    private static final String GOOGLEBOT =
            "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)";
    private static final String CHROME = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/151.0.0.0 Safari/537.36";
    private static final String GOOGLEBOT_SENT =
            "user_agent=Mozilla%2F5.0%20%28compatible%3B%20Googlebot%2F2.1%3B%20%2Bhttp%3A%2F%2Fwww.google.com"
                    + "%2Fbot.html%29";

    /** A request as the core sees it: the peer, and its User-Agent header or null. */
    private record Req(String ip, String userAgent) {}

    // A whole answer whose address is a bot's, with `extra` members beside it.
    private static String botAnswer(String ip, String extra) {
        return StubHttpClient.answer(ip, extra).replace("\"is_bot\": false", "\"is_bot\": true");
    }

    private static String answer(String ip, String verdict) {
        return botAnswer(ip, verdict == null ? null
                : "\"user_agent\": {\"agent\": \"Googlebot\", \"kind\": \"bot\", \"verdict\": \"" + verdict + "\"}");
    }

    // 66.249.66.1 verified, 98.97.1.1 spoofed, 45.83.91.1 not_bot, 203.0.114.7 with no verdict.
    private static StubHttpClient origin() {
        return StubHttpClient.of(Map.of(
                "66.249.66.1", StubHttpClient.Route.ok(answer("66.249.66.1", "verified")),
                "98.97.1.1", StubHttpClient.Route.ok(answer("98.97.1.1", "spoofed")),
                "45.83.91.1", StubHttpClient.Route.ok(answer("45.83.91.1", "not_bot")),
                "203.0.114.7", StubHttpClient.Route.ok(answer("203.0.114.7", null))));
    }

    private static String crawler(int n) {
        return "Mozilla/5.0 (compatible; Examplebot/" + n + ".0)";
    }

    // Any address, answering `verdict` to any agent that arrives (none to a lookup without one), and
    // `bot` as the answer's own say on the address when given.
    private static StubHttpClient anyOrigin(String verdict, String bot) {
        StubHttpClient[] self = new StubHttpClient[1];
        self[0] = StubHttpClient.responding(ip -> {
            boolean sent = sentAgent(self[0], self[0].calls.size() - 1) != null;
            List<String> extra = new ArrayList<>();
            if (bot != null) {
                extra.add("\"bot\": " + bot);
            }
            if (sent) {
                extra.add("\"user_agent\": {\"agent\": \"Googlebot\", \"kind\": \"bot\", "
                        + "\"verdict\": \"" + verdict + "\"}");
            }
            return StubHttpClient.Route.ok(botAnswer(ip, extra.isEmpty() ? null : String.join(", ", extra)));
        });
        return self[0];
    }

    // The agent a call carried, null for an address-only lookup.
    private static String sentAgent(StubHttpClient http, int call) {
        String query = query(http, call);
        if (query == null) {
            return null;
        }
        String prefix = "user_agent=";
        assertTrue(query.startsWith(prefix), query);
        return URLDecoder.decode(query.substring(prefix.length()), StandardCharsets.UTF_8);
    }

    private static List<String> agents(StubHttpClient http) {
        List<String> sent = new ArrayList<>();
        for (int call = 0; call < http.calls.size(); call++) {
            sent.add(sentAgent(http, call));
        }
        return sent;
    }

    private static Core<Req> core(StubHttpClient http, Options<Req> options) {
        InternetData client = InternetData.builder().httpClient(http).build();
        return new Core<>(options.client(client), Req::ip, Req::userAgent);
    }

    // The bot-refusing condition with allowBots on, over an uncached client: every request reaches
    // the origin, so what arrived is what the core sent.
    private static Core<Req> refusingBots(StubHttpClient http) {
        InternetData client = InternetData.builder().httpClient(http).cacheEnabled(false).build();
        Options<Req> options = new Options<Req>().allowBots(true).blockCondition(Map.of("is_bot", true));
        return new Core<>(options.client(client), Req::ip, Req::userAgent);
    }

    private static String query(StubHttpClient http, int call) {
        return URI.create(http.calls.get(call)).getRawQuery();
    }

    // The addresses whose agents the core remembers, read from its cache.
    private static int remembered(Core<Req> core) throws ReflectiveOperationException {
        Field agents = Core.class.getDeclaredField("agents");
        agents.setAccessible(true);
        Object record = agents.get(core);
        Field seen = record.getClass().getDeclaredField("seen");
        seen.setAccessible(true);
        Cache<?, ?> cache = (Cache<?, ?>) seen.get(record);
        cache.cleanUp();
        return cache.asMap().size();
    }

    // A header the selector reads can hold anything, at any length, so nothing but a public address
    // earns a record.
    @Test
    void twoThousandLongClientAddressesKeepNoRecord() throws Exception {
        StubHttpClient http = anyOrigin("verified", null);
        Core<Req> core = core(http, new Options<Req>().allowBots(true).onWarn(warning -> { }));
        String filler = "z".repeat(8_000);
        for (int i = 0; i < 1_000; i++) {
            core.evaluate(new Req(filler + i, GOOGLEBOT));
            core.evaluate(new Req("fe80::1%" + filler + i, GOOGLEBOT));
        }
        assertEquals(0, remembered(core));
        assertEquals(List.of(), http.calls);
    }

    @Test
    void anAddressThatIsNotPublicOrIsNoneKeepsNoRecord() throws Exception {
        Core<Req> core = core(anyOrigin("verified", null), new Options<Req>().allowBots(true)
                .onWarn(warning -> { }));
        for (String ip : List.of("10.0.0.1", "127.0.0.1", "::1", "fe80::1%eth0", "::ffff:192.168.1.1",
                "example.com", "256.1.1.1", "1.2.3", "1:2:3", "::g", "[2606:4700:4700::1111]x",
                "2606:4700:4700::1111/64", "AS15169")) {
            core.evaluate(new Req(ip, GOOGLEBOT));
            assertEquals(0, remembered(core), ip);
        }
    }

    // A zone or another spelling is the same address: one record, and its four agents and no more.
    @Test
    void aZoneOrASpellingEarnsAnAddressNoRecordOfItsOwn() throws Exception {
        StubHttpClient http = anyOrigin("verified", null);
        Core<Req> core = core(http, new Options<Req>().allowBots(true).onWarn(warning -> { }));
        List<String> forms = List.of("2001:4860:4801:10::1", "2001:4860:4801:10::1%eth0",
                "2001:4860:4801:0010:0000:0000:0000:0001", "2001:4860:4801:10:0:0:0:1%2", "2001:4860:4801:10::1%x",
                "[2001:4860:4801:10::1]:443");
        for (int i = 0; i < forms.size(); i++) {
            core.evaluate(new Req(forms.get(i), crawler(i)));
        }
        assertEquals(1, remembered(core));
        assertEquals(4, agents(http).stream().filter(agent -> agent != null).count());

        for (String ip : List.of("8.8.8.8", "008.008.008.008", "::ffff:8.8.8.8", "0:0:0:0:0:ffff:808:808")) {
            core.evaluate(new Req(ip, GOOGLEBOT));
        }
        assertEquals(2, remembered(core));
    }

    @Test
    void offByDefaultItSendsNoAgentAndAVerifiedCrawlerIsRefused() {
        StubHttpClient http = origin();
        Lookup lookup = core(http, new Options<Req>().blockCondition(Map.of("is_bot", true)))
                .evaluate(new Req("66.249.66.1", GOOGLEBOT));
        assertTrue(lookup.isBlocked());
        assertEquals(null, query(http, 0));
    }

    @Test
    void onAVerifiedCrawlerPassesAConditionItMeetsWithItsAnswerAttached() {
        StubHttpClient http = origin();
        Lookup lookup = core(http, new Options<Req>().allowBots(true).blockCondition(Map.of("is_bot", true)))
                .evaluate(new Req("66.249.66.1", GOOGLEBOT));
        assertFalse(lookup.isBlocked());
        Result result = lookup.result().orElseThrow();
        assertEquals(UserAgentVerdict.VerdictEnum.VERIFIED, result.userAgent().orElseThrow().getVerdict());
        assertEquals(GOOGLEBOT_SENT, query(http, 0), "the request's own agent reached the origin");
    }

    @Test
    void onASpoofedOrNotBotAnswerIsStillRefused() {
        StubHttpClient http = origin();
        Core<Req> core = core(http, new Options<Req>().allowBots(true).blockCondition(Map.of("is_bot", true)));
        assertTrue(core.evaluate(new Req("98.97.1.1", GOOGLEBOT)).isBlocked());
        assertTrue(core.evaluate(new Req("45.83.91.1", GOOGLEBOT)).isBlocked());
        assertEquals(GOOGLEBOT_SENT, query(http, 0));
        assertEquals(GOOGLEBOT_SENT, query(http, 1));
    }

    @Test
    void aConditionOnTheVerdictRefusesAForgedCrawlerOnlyWithAllowBotsOn() {
        Map<String, Object> forged = Map.of("user_agent", Map.of("verdict", "spoofed"));
        StubHttpClient http = origin();
        Core<Req> on = core(http, new Options<Req>().allowBots(true).blockCondition(forged));
        assertTrue(on.evaluate(new Req("98.97.1.1", GOOGLEBOT)).isBlocked());
        assertFalse(on.evaluate(new Req("66.249.66.1", GOOGLEBOT)).isBlocked());

        StubHttpClient offHttp = StubHttpClient.of(Map.of(
                "98.97.1.1", StubHttpClient.Route.ok(answer("98.97.1.1", null))));
        List<String> warnings = new ArrayList<>();
        Core<Req> off = core(offHttp, new Options<Req>().blockCondition(forged).onWarn(warnings::add));
        assertFalse(off.evaluate(new Req("98.97.1.1", GOOGLEBOT)).isBlocked());
        assertEquals(null, query(offHttp, 0));
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("user_agent"), warnings.get(0));
    }

    @Test
    void anAbsentOrEmptyHeaderSendsNone() {
        StubHttpClient http = origin();
        Core<Req> core = core(http, new Options<Req>().allowBots(true).blockCondition(Map.of("is_bot", true))
                .onMissingField(Options.OnMissingField.THROW));
        assertTrue(core.evaluate(new Req("203.0.114.7", null)).isBlocked());
        assertTrue(core.evaluate(new Req("45.83.91.1", "")).isBlocked());
        assertEquals(null, query(http, 0));
        assertEquals(null, query(http, 1));
    }

    @Test
    void aSentAgentWithNoVerdictInAServedAnswerIsReportedOnce() {
        StubHttpClient http = origin();
        List<String> warnings = new ArrayList<>();
        Core<Req> core = core(http, new Options<Req>().allowBots(true).onWarn(warnings::add));
        Lookup first = core.evaluate(new Req("203.0.114.7", GOOGLEBOT));
        core.evaluate(new Req("203.0.114.7", GOOGLEBOT));
        core.evaluate(new Req("66.249.66.1", GOOGLEBOT));
        assertFalse(first.isBlocked());
        assertTrue(first.result().isPresent());
        assertEquals(1, warnings.size(), String.valueOf(warnings));
        assertTrue(warnings.get(0).contains("user_agent"), warnings.get(0));
        assertEquals(GOOGLEBOT_SENT, query(http, 0));

        Core<Req> throwing = core(origin(), new Options<Req>().allowBots(true)
                .onMissingField(Options.OnMissingField.THROW));
        assertThrows(IllegalStateException.class, () -> throwing.evaluate(new Req("203.0.114.7", GOOGLEBOT)));

        List<String> ignored = new ArrayList<>();
        core(origin(), new Options<Req>().allowBots(true).onMissingField(Options.OnMissingField.IGNORE)
                .onWarn(ignored::add)).evaluate(new Req("203.0.114.7", GOOGLEBOT));
        assertEquals(List.of(), ignored);
    }

    @Test
    void onlyAnAgentNamingACrawlerIsSentAsTheCorpusSays() throws IOException {
        JsonNode corpus = new ObjectMapper().readTree(Path.of("testdata", "testdata.json").toFile())
                .get("crawlerAgents");
        assertTrue(corpus.get("crawlers").size() > 0 && corpus.get("others").size() > 0);
        for (JsonNode ua : corpus.get("crawlers")) {
            assertTrue(Core.namesCrawler(ua.asText()), ua.asText());
        }
        for (JsonNode ua : corpus.get("others")) {
            assertFalse(Core.namesCrawler(ua.asText()), ua.asText());
        }
        for (JsonNode term : corpus.get("terms")) {
            String inText = "x " + term.asText().toUpperCase(Locale.ROOT) + " y";
            assertTrue(Core.namesCrawler(inText), inText);
        }
        assertTrue(Core.namesCrawler("BARKROWLER"));
        assertFalse(Core.namesCrawler("BAR" + (char) 0x212A + "ROWLER"), "A to Z only, no Unicode lowercase");

        StubHttpClient http = anyOrigin("not_bot", null);
        Lookup lookup = refusingBots(http).evaluate(new Req("66.249.66.1", CHROME));
        assertEquals(Arrays.asList((String) null), agents(http), "a browser's agent stays off the lookup");
        assertTrue(lookup.isBlocked());
    }

    @Test
    void oneAddressIsLookedUpWithAtMostFourCrawlerAgentsAndNonePassesPastThem() {
        assertEquals(4, Core.MAX_AGENTS_PER_ADDRESS);
        StubHttpClient http = anyOrigin("verified", null);
        Core<Req> core = refusingBots(http);
        for (int n = 1; n <= 4; n++) {
            assertFalse(core.evaluate(new Req("66.249.66.1", crawler(n))).isBlocked(), "agent " + n);
        }
        Lookup past = core.evaluate(new Req("66.249.66.1", crawler(5)));
        assertTrue(past.isBlocked(), "an agent past the bound is never let through as verified");
        assertTrue(past.result().orElseThrow().userAgent().isEmpty());
        assertFalse(core.evaluate(new Req("66.249.66.1", crawler(1))).isBlocked(), "a known agent is sent");
        assertEquals(Arrays.asList(crawler(1), crawler(2), crawler(3), crawler(4), null, crawler(1)),
                agents(http));

        assertFalse(core.evaluate(new Req("66.249.66.2", crawler(5))).isBlocked(), "another address");
        assertEquals(crawler(5), sentAgent(http, http.calls.size() - 1));
    }

    @Test
    void pastTheBoundAnAddressItsOperatorVouchesForStillPasses() {
        StubHttpClient http = anyOrigin("verified", "{\"verified\": true}");
        Core<Req> core = refusingBots(http);
        for (int n = 1; n <= 5; n++) {
            assertFalse(core.evaluate(new Req("66.249.66.1", crawler(n))).isBlocked(), "agent " + n);
        }
        assertEquals(null, sentAgent(http, http.calls.size() - 1));
        assertTrue(core.evaluate(new Req("66.249.66.1", CHROME)).isBlocked(),
                "a browser on that address is judged as the condition says");
    }

    @Test
    void aConditionOnTheVerdictIsNoPlanGapForARequestThatSentNoAgent() {
        Map<String, Object> forged = Map.of("user_agent", Map.of("verdict", "spoofed"));
        for (String header : new String[] {CHROME, null}) {
            StubHttpClient http = anyOrigin("spoofed", null);
            List<String> warnings = new ArrayList<>();
            Core<Req> core = core(http, new Options<Req>().allowBots(true).blockCondition(forged)
                    .onMissingField(Options.OnMissingField.THROW).onWarn(warnings::add));
            assertFalse(core.evaluate(new Req("66.249.66.1", header)).isBlocked(), String.valueOf(header));
            assertEquals(Arrays.asList((String) null), agents(http));
            assertEquals(List.of(), warnings);
        }

        StubHttpClient http = anyOrigin("spoofed", null);
        Core<Req> past = core(http, new Options<Req>().allowBots(true).blockCondition(forged)
                .onMissingField(Options.OnMissingField.THROW));
        for (int n = 1; n <= 4; n++) {
            assertTrue(past.evaluate(new Req("66.249.66.1", crawler(n))).isBlocked(), "agent " + n);
        }
        assertFalse(past.evaluate(new Req("66.249.66.1", crawler(5))).isBlocked(), "past the bound, no gap either");
        assertEquals(null, sentAgent(http, http.calls.size() - 1));

        StubHttpClient offHttp = anyOrigin("spoofed", null);
        List<String> warned = new ArrayList<>();
        core(offHttp, new Options<Req>().blockCondition(forged).onWarn(warned::add))
                .evaluate(new Req("66.249.66.1", CHROME));
        assertEquals(1, warned.size(), "off, a condition on the verdict can never match, and says so");
    }

    @Test
    void everyOtherMemberIsStillReportedForARequestThatSentNoAgent() {
        StubHttpClient http = anyOrigin("spoofed", null);
        List<String> warnings = new ArrayList<>();
        core(http, new Options<Req>().allowBots(true)
                .blockCondition(Map.of("user_agent", Map.of("verdict", "spoofed"), "is_vpn", true))
                .onWarn(warnings::add)).evaluate(new Req("66.249.66.1", CHROME));
        assertEquals(Arrays.asList((String) null), agents(http));
        assertEquals(1, warnings.size(), String.valueOf(warnings));
        assertTrue(warnings.get(0).contains("is_vpn") && !warnings.get(0).contains("user_agent"), warnings.get(0));
    }

    @Test
    void aVerdictConditionIsStillReportedWhenTheAgentWasSentAndTheAnswerLacksIt() {
        StubHttpClient http = origin();
        List<String> warnings = new ArrayList<>();
        core(http, new Options<Req>().allowBots(true)
                .blockCondition(Map.of("user_agent", Map.of("verdict", "spoofed"))).onWarn(warnings::add))
                .evaluate(new Req("203.0.114.7", GOOGLEBOT));
        assertEquals(GOOGLEBOT_SENT, query(http, 0));
        assertTrue(warnings.stream().anyMatch(w -> w.startsWith("blockCondition names user_agent")),
                String.valueOf(warnings));
    }

    @Test
    void aBogonPeerSendsNothingAndIsNotReported() {
        StubHttpClient http = origin();
        List<String> warnings = new ArrayList<>();
        Core<Req> core = core(http, new Options<Req>().allowBots(true).onMissingField(Options.OnMissingField.THROW)
                .onWarn(warnings::add));
        Lookup lookup = core.evaluate(new Req("10.0.0.1", GOOGLEBOT));
        assertTrue(lookup.result().orElseThrow().isBogon());
        assertEquals(0, http.calls.size());
        warnings.forEach(w -> assertFalse(w.contains("user_agent"), w));
    }

    // A bogon peer, local development behind no proxy, is answered locally in the widest shape and
    // carries no verdict, which no plan gap explains: onMissingField set to throw answered a
    // crawler's request there with an error, and warn logged that the plan lacks the member. Every
    // peer and action is run and each failure named, so one red case does not hide the others.
    @Test
    void aBogonPeerWithACrawlerAgentIsNoPlanGap() {
        Map<String, Object> forged = Map.of("user_agent", Map.of("verdict", "spoofed"));
        List<String> problems = new ArrayList<>();
        for (String peer : new String[] {"127.0.0.1", "10.0.0.1", "::1"}) {
            for (Options.OnMissingField action
                    : new Options.OnMissingField[] {Options.OnMissingField.THROW, Options.OnMissingField.WARN}) {
                String label = peer + ", " + action;
                StubHttpClient http = anyOrigin("spoofed", null);
                List<String> warnings = new ArrayList<>();
                Core<Req> core = core(http, new Options<Req>().allowBots(true).blockCondition(forged)
                        .onMissingField(action).onWarn(warnings::add));
                Lookup lookup;
                try {
                    lookup = core.evaluate(new Req(peer, GOOGLEBOT));
                } catch (IllegalStateException e) {
                    problems.add(label + ": reported a plan gap for a bogon: " + e.getMessage());
                    continue;
                }
                if (lookup.isBlocked() || !lookup.result().orElseThrow().isBogon()) {
                    problems.add(label + ": want an unblocked bogon answer, got " + lookup);
                }
                for (String warning : warnings) {
                    if (warning.contains("does not include")) {
                        problems.add(label + ": warned of a plan gap: " + warning);
                    }
                }
                if (!http.calls.isEmpty()) {
                    problems.add(label + ": a bogon reached the origin: " + http.calls);
                }
                List<String> missing = Condition.missingMembers(List.of(forged), lookup.result().orElseThrow());
                if (!missing.isEmpty()) {
                    problems.add(label + ": the answer reports " + missing + " missing");
                }
            }
        }
        assertEquals(List.of(), problems);
    }

    // An answer to a lookup sent without the agent has no user_agent, just as on a plan that does not
    // include the verdict, so the lookup has to say which it was.
    @Test
    void anAgentPastTheBoundIsSaidToBeWithheld() {
        StubHttpClient http = anyOrigin("spoofed", null);
        Core<Req> core = refusingBots(http);
        List<Boolean> said = new ArrayList<>();
        for (int n = 1; n <= 5; n++) {
            said.add(core.evaluate(new Req("66.249.66.1", crawler(n))).isAgentWithheld());
        }
        assertEquals(List.of(false, false, false, false, true), said);
        assertEquals(null, sentAgent(http, http.calls.size() - 1));
        assertFalse(core.evaluate(new Req("66.249.66.1", crawler(1))).isAgentWithheld(), "a known agent is sent");
    }

    @Test
    void aNameCutOffTheAgentIsSaidToBeWithheldAndJudgedAsOneNamingNone() {
        // A verified bot address, which lets a request past the bound through but never one that named none.
        StubHttpClient http = anyOrigin("verified", "{\"verified\": true}");
        Core<Req> core = refusingBots(http);

        Lookup cut = core.evaluate(new Req("66.249.66.1", "a".repeat(1100) + " " + GOOGLEBOT));
        assertTrue(cut.isAgentWithheld());
        assertTrue(cut.isBlocked());
        assertEquals(null, sentAgent(http, 0));

        Lookup kept = core.evaluate(new Req("66.249.66.1", GOOGLEBOT + " " + "a".repeat(1100)));
        assertFalse(kept.isAgentWithheld(), "cut, but its name is sent");
        assertEquals(1024, sentAgent(http, 1).length());
    }

    @Test
    void aFailedLookupStillSaysItsAgentWasWithheld() {
        StubHttpClient http = StubHttpClient.responding(ip -> new StubHttpClient.Route(400, "{\"error\":\"no\"}", Map.of()));
        Core<Req> core = refusingBots(http);
        List<Boolean> said = new ArrayList<>();
        for (int n = 1; n <= 5; n++) {
            Lookup lookup = core.evaluate(new Req("66.249.66.1", crawler(n)));
            assertTrue(lookup.error().isPresent());
            said.add(lookup.isAgentWithheld());
        }
        assertEquals(List.of(false, false, false, false, true), said);
        assertTrue(core.evaluate(new Req("66.249.66.2", "a".repeat(1100) + " " + GOOGLEBOT)).isAgentWithheld());
    }

    @Test
    void nothingIsSaidToBeWithheldWhereThereWasNothingToSend() {
        String late = "a".repeat(1100) + " " + GOOGLEBOT;
        Core<Req> on = refusingBots(anyOrigin("verified", null));
        for (String agent : new String[] {CHROME, CHROME + " " + "a".repeat(1100), "", null}) {
            assertFalse(on.evaluate(new Req("66.249.66.1", agent)).isAgentWithheld(), String.valueOf(agent));
        }
        Core<Req> off = core(anyOrigin("verified", null), new Options<Req>());
        for (String agent : new String[] {GOOGLEBOT, late}) {
            for (String ip : List.of("10.0.0.1", "example.com")) {
                assertFalse(on.evaluate(new Req(ip, agent)).isAgentWithheld(), ip);
            }
            assertFalse(off.evaluate(new Req("66.249.66.1", agent)).isAgentWithheld(), "allowBots off");
        }
    }

    @Test
    void allowBotsWithoutAHeaderReaderIsRefusedAtConstruction() {
        Options<Req> options = new Options<Req>().allowBots(true).client(InternetData.create());
        assertThrows(IllegalArgumentException.class, () -> new Core<>(options, Req::ip));
    }
}
