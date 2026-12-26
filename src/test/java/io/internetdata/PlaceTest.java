package io.internetdata;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.internetdata.middleware.Bound;
import io.internetdata.middleware.Condition;
import io.internetdata.middleware.Core;
import io.internetdata.middleware.Lookup;
import io.internetdata.middleware.Options;
import io.internetdata.model.PlaceDetail;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * {@code is_place} and {@code place}, a paid plan's members: whether the address's range serves a
 * place, such as an airport, and which. The place's own point is a number or {@code null}, the
 * spec's first nullable members: a null reads null and never 0, a number reads as a double, and
 * anything else is an answer this client cannot read, as it is for every other member.
 */
class PlaceTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String IP = "37.218.227.5";
    private static JsonNode corpus;

    @BeforeAll
    static void loadCorpus() throws IOException {
        corpus = MAPPER.readTree(Path.of("testdata", "testdata.json").toFile());
    }

    // The corpus's paid answer carrying every detail, its place populated.
    private static ObjectNode served() {
        for (JsonNode c : corpus.get("lookup")) {
            if (c.get("name").asText().equals("paid-every-detail")) {
                ObjectNode body = c.get("body").deepCopy();
                body.put("ip", IP);
                assertEquals(true, body.get("is_place").asBoolean());
                assertEquals("airport", body.get("place").get("category").asText());
                return body;
            }
        }
        throw new AssertionError("no paid-every-detail in the corpus's lookup cases");
    }

    private static ObjectNode withPoint(ObjectNode body, Object latitude, Object longitude) {
        ObjectNode place = (ObjectNode) body.get("place");
        put(place, "latitude", latitude);
        put(place, "longitude", longitude);
        return body;
    }

    private static void put(ObjectNode place, String member, Object value) {
        if (value == null) {
            place.putNull(member);
        } else if (value instanceof JsonNode node) {
            place.set(member, node);
        } else if (value instanceof Double number) {
            place.put(member, number);
        } else {
            place.put(member, value.toString());
        }
    }

    private static InternetData serving(ObjectNode body, int retries) throws IOException {
        StubHttpClient http = StubHttpClient.of(Map.of(body.get("ip").asText(),
                StubHttpClient.Route.ok(MAPPER.writeValueAsString(body))));
        return InternetData.builder().httpClient(http).apiKey("k").cacheEnabled(false).retries(retries).build();
    }

    private static List<Result> eachCall(ObjectNode body) throws IOException {
        String entry = MAPPER.writeValueAsString(body);
        StubHttpClient http = StubHttpClient.of(Map.of(IP, StubHttpClient.Route.ok(entry),
                "myip", StubHttpClient.Route.ok(entry))).answeringBatchWith(StubHttpClient.Route.ok(
                        "{\"results\": {\"" + IP + "\": " + entry + "}, \"errors\": {}}"));
        try (InternetData client = InternetData.builder().httpClient(http).apiKey("k").cacheEnabled(false).build()) {
            return List.of(client.lookup(IP), client.myIp(), client.lookupBatch(List.of(IP)).get(IP).orElseThrow());
        }
    }

    @Test
    void aServedPlaceWithANumericPointIsATypedMemberOfEachAnswer() throws IOException {
        for (Result result : eachCall(served())) {
            assertEquals(true, result.isPlace().orElseThrow());
            PlaceDetail place = result.place().orElseThrow();
            assertEquals("airport", place.getCategory());
            assertEquals("London Heathrow Airport", place.getName());
            assertEquals("Heathrow Airport Holdings", place.getBrand());
            assertEquals("London", place.getCity());
            assertEquals("England", place.getRegion());
            assertEquals("place", place.getCoordPrecision());
            assertEquals("GB", place.getCountry());
            assertEquals("LHR", place.getIata());
            assertEquals("medium", place.getConfidence());
            assertEquals(51.472, place.getLatitude());
            assertEquals(-0.46145, place.getLongitude());
            assertTrue(result.raw().getPlace().getLatitude() instanceof Double);
        }
    }

    // The corpus's own place, member by member through the typed accessors, the point included.
    @Test
    void everyMemberOfTheCorporasPlaceIsReadByItsTypedAccessor() throws IOException {
        ObjectNode body = served();
        JsonNode wire = body.get("place");
        try (InternetData client = serving(body, 0)) {
            PlaceDetail place = client.lookup(IP).place().orElseThrow();

            assertEquals(wire.get("category").asText(), place.getCategory());
            assertEquals(wire.get("name").asText(), place.getName());
            assertEquals(wire.get("brand").asText(), place.getBrand());
            assertEquals(wire.get("latitude").asDouble(), place.getLatitude());
            assertEquals(wire.get("longitude").asDouble(), place.getLongitude());
            assertEquals(wire.get("coord_precision").asText(), place.getCoordPrecision());
            assertEquals(wire.get("city").asText(), place.getCity());
            assertEquals(wire.get("region").asText(), place.getRegion());
            assertEquals(wire.get("country").asText(), place.getCountry());
            assertEquals(wire.get("iata").asText(), place.getIata());
            assertEquals(wire.get("confidence").asText(), place.getConfidence());
            assertEquals(11, wire.size(), "a member the typed class does not read");
        }
    }

    @Test
    void aServedNullPointReadsNullAndNeverZero() throws IOException {
        for (Result result : eachCall(withPoint(served(), null, null))) {
            assertEquals(true, result.isPlace().orElseThrow());
            PlaceDetail place = result.place().orElseThrow();
            assertNull(place.getLatitude());
            assertNull(place.getLongitude());
            assertEquals("airport", place.getCategory());
            assertEquals("LHR", place.getIata());
        }
    }

    @Test
    void onePointMemberNullAndTheOtherANumberAreEachReadAsServed() throws IOException {
        try (InternetData client = serving(withPoint(served(), null, 54.64924), 0)) {
            PlaceDetail place = client.lookup(IP).place().orElseThrow();
            assertNull(place.getLatitude());
            assertEquals(54.64924, place.getLongitude());
        }
        try (InternetData client = serving(withPoint(served(), 24.44097, null), 0)) {
            PlaceDetail place = client.lookup(IP).place().orElseThrow();
            assertEquals(24.44097, place.getLatitude());
            assertNull(place.getLongitude());
        }
    }

    // A place with no point at all: the members left out, as a plan below the one that serves them
    // would leave them.
    @Test
    void aPointLeftOutReadsNullToo() throws IOException {
        ObjectNode body = served();
        ((ObjectNode) body.get("place")).remove(List.of("latitude", "longitude"));
        try (InternetData client = serving(body, 0)) {
            PlaceDetail place = client.lookup(IP).place().orElseThrow();
            assertNull(place.getLatitude());
            assertNull(place.getLongitude());
            assertEquals("London Heathrow Airport", place.getName());
        }
    }

    @Test
    void aPointNumberIsADoubleAndAZeroIsAZeroNotAbsent() throws IOException {
        for (String number : List.of("0", "0.0", "-0.0", "51", "-90", "180.5", "1e1", "51.47750000000001")) {
            ObjectNode body = withPoint(served(), MAPPER.readTree(number), MAPPER.readTree(number));
            try (InternetData client = serving(body, 0)) {
                PlaceDetail place = client.lookup(IP).place().orElseThrow();
                assertEquals(Double.parseDouble(number), place.getLatitude(), number);
                assertEquals(Double.parseDouble(number), place.getLongitude(), number);
            }
        }
    }

    // Neither a number nor null: the answer cannot be read, so it is a retried server error carrying
    // the status, as for every other member of the wrong type.
    @Test
    void aPointThatIsNotANumberOrNullIsARetriedServerError() throws IOException {
        for (String member : List.of("latitude", "longitude")) {
            for (String form : List.of("\"x\"", "\"51.4775\"", "\"\"", "true", "false", "[]", "{}", "[51.4]")) {
                ObjectNode body = served();
                ((ObjectNode) body.get("place")).set(member, MAPPER.readTree(form));
                String label = member + " = " + form;
                StubHttpClient http = StubHttpClient.of(Map.of(IP,
                        StubHttpClient.Route.ok(MAPPER.writeValueAsString(body))));
                try (InternetData client = InternetData.builder().httpClient(http).apiKey("k")
                        .cacheEnabled(false).retries(1).build()) {
                    InternetDataException err = assertThrows(InternetDataException.class,
                            () -> client.lookup(IP), label);
                    assertEquals(ErrorKind.SERVER_ERROR, err.kind(), label);
                    assertEquals(200, err.statusCode().orElseThrow(), label);
                    assertEquals(2, http.calls.size(), label + ": retried");
                }
            }
        }
    }

    @Test
    void aFlagOrAPlaceOfTheWrongTypeIsARetriedServerError() throws IOException {
        List<String[]> forms = new ArrayList<>();
        for (String form : List.of("\"true\"", "\"x\"", "1", "0", "[]", "{}")) {
            forms.add(new String[] {"is_place", form});
        }
        for (String form : List.of("\"x\"", "true", "1", "[]")) {
            forms.add(new String[] {"place", form});
        }
        for (String[] one : forms) {
            ObjectNode body = served();
            body.set(one[0], MAPPER.readTree(one[1]));
            String label = one[0] + " = " + one[1];
            StubHttpClient http = StubHttpClient.of(Map.of(IP,
                    StubHttpClient.Route.ok(MAPPER.writeValueAsString(body))));
            try (InternetData client = InternetData.builder().httpClient(http).apiKey("k")
                    .cacheEnabled(false).retries(1).build()) {
                InternetDataException err = assertThrows(InternetDataException.class, () -> client.lookup(IP), label);
                assertEquals(ErrorKind.SERVER_ERROR, err.kind(), label);
                assertEquals(2, http.calls.size(), label + ": retried");
            }
        }
    }

    @Test
    void aFreeAnswerReadsTheFlagAndItsDetailAbsent() throws IOException {
        ObjectNode free = (ObjectNode) MAPPER.readTree(StubHttpClient.answer(IP));
        try (InternetData client = serving(free, 0)) {
            Result result = client.lookup(IP);

            assertTrue(result.isPlace().isEmpty());
            assertTrue(result.place().isEmpty());
            assertNull(result.raw().getIsPlace());
            assertNull(result.raw().getPlace());
            assertEquals(IP, result.ip());
            List<Map<String, Object>> conditions = List.of(Map.of("is_place", true));
            assertEquals(List.of("is_place"), Condition.missingMembers(conditions, result));
            assertFalse(Condition.matches(conditions, result));
        }
    }

    @Test
    void aFalseFlagReadsFalseWithAnEmptyDetail() throws IOException {
        ObjectNode body = served();
        body.put("is_place", false);
        body.putObject("place");
        try (InternetData client = serving(body, 0)) {
            Result result = client.lookup(IP);

            assertEquals(false, result.isPlace().orElseThrow());
            PlaceDetail place = result.place().orElseThrow();
            assertNull(place.getCategory());
            assertNull(place.getLatitude());
            assertNull(place.getLongitude());
            assertEquals(List.of(), Condition.missingMembers(List.of(Map.of("is_place", true)), result));
        }
    }

    @Test
    void aBogonCarriesTheFlagFalseAndTheDetailEmpty() {
        try (InternetData client = InternetData.builder().httpClient(StubHttpClient.of(Map.of())).build()) {
            Result bogon = client.lookup("10.0.0.7");

            assertEquals(false, bogon.isPlace().orElseThrow());
            PlaceDetail place = bogon.place().orElseThrow();
            assertNotNull(place);
            assertNull(place.getCategory());
            assertNull(place.getLatitude());
            List<Map<String, Object>> conditions = List.of(Map.of("is_place", true));
            assertFalse(Condition.matches(conditions, bogon));
            assertEquals(List.of(), Condition.missingMembers(conditions, bogon));
        }
    }

    // A condition on the flag, on the category and on the point is refused from a place's address (a
    // PUBLIC peer, which the lookup is made for) and passes another visitor's; over a free answer,
    // which lacks the members, it is a plan gap and blocks nothing; and a null point never meets a
    // bound and is reported missing.
    @Test
    void aPlaceConditionMatchesAServedPlaceAndAFreeBodyIsAPlanGap() throws IOException {
        ObjectNode airport = served();
        airport.put("ip", "66.249.66.1");
        ObjectNode noPoint = withPoint(served(), null, null);
        noPoint.put("ip", "66.249.66.2");
        ObjectNode visitor = served();
        visitor.put("ip", "45.83.91.1");
        visitor.put("is_place", false);
        visitor.putObject("place");
        StubHttpClient http = StubHttpClient.of(Map.of(
                "66.249.66.1", StubHttpClient.Route.ok(MAPPER.writeValueAsString(airport)),
                "66.249.66.2", StubHttpClient.Route.ok(MAPPER.writeValueAsString(noPoint)),
                "45.83.91.1", StubHttpClient.Route.ok(MAPPER.writeValueAsString(visitor)),
                "8.8.4.4", StubHttpClient.Route.ok(StubHttpClient.answer("8.8.4.4"))));
        List<Map<String, Object>> flag = List.of(Map.of("is_place", true));
        List<Map<String, Object>> category = List.of(Map.of("place", Map.of("category", "airport")));
        List<Map<String, Object>> point = List.of(Map.of("place", Map.of("latitude", Bound.gte(50))));
        try (InternetData client = InternetData.builder().httpClient(http).apiKey("k")
                .cacheEnabled(false).retries(0).build()) {
            for (List<Map<String, Object>> conditions : List.of(flag, category, point)) {
                List<String> warnings = new ArrayList<>();
                Core<String> core = new Core<>(new Options<String>().client(client)
                        .blockCondition(conditions.get(0)).onWarn(warnings::add), request -> request);

                Lookup refused = core.evaluate("66.249.66.1");
                assertTrue(refused.isBlocked(), conditions.toString());
                assertEquals(true, refused.result().orElseThrow().isPlace().orElseThrow());
                assertEquals(List.of(), warnings);

                Lookup passed = core.evaluate("45.83.91.1");
                assertFalse(passed.isBlocked(), conditions.toString());
                assertEquals(false, passed.result().orElseThrow().isPlace().orElseThrow());
                assertEquals(List.of(), warnings);

                Lookup unknown = core.evaluate("66.249.66.2");
                assertEquals(conditions != point, unknown.isBlocked(), conditions.toString());
                if (conditions == point) {
                    assertEquals(List.of("place.latitude"),
                            Condition.missingMembers(conditions, unknown.result().orElseThrow()));
                }

                Lookup free = core.evaluate("8.8.4.4");
                assertFalse(free.isBlocked());
                assertTrue(free.result().orElseThrow().isPlace().isEmpty());
                assertTrue(warnings.stream().anyMatch(w -> w.contains("place")), warnings.toString());
            }
        }
    }
}
