package com.processing.api;

import com.processing.api.support.Api;
import com.processing.api.support.Data;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.hamcrest.Matchers.*;

// Основание: docs/api-spec.md, CardController, CardServiceImpl и DTO common/cardmanagement.
class CardsApiTest extends Api {
    @Test
    void createAndReadCard() {
        // given
        var body = Data.card(10000, 1000, 10000);
        // when
        Response response = api("gateway").body(body).post("/api/cards");
        // then
        String pan = response.then().statusCode(201).body("id", matchesPattern("[a-f0-9-]{36}"))
                .body("pan", matchesPattern("400000\\d{10}"))
                .body("expiryDate", matchesPattern("\\d{4}-\\d{2}"))
                .body("bin", equalTo("400000")).body("cardholderName", equalTo(body.get("cardholderName")))
                .body("currencyCode", equalTo("643")).body("availableBalance", equalTo(10000))
                .body("dailyLimit", equalTo(1000)).body("monthlyLimit", equalTo(10000))
                .body("status", equalTo("ACTIVE")).body("issuerId", equalTo("ISS001"))
                .body("createdAt", notNullValue()).extract().path("pan");
        api("gateway").get("/api/cards/" + pan).then().statusCode(200)
                .body("id", equalTo(response.path("id"))).body("pan", equalTo(pan))
                .header("X-Cache", equalTo("MISS"));
        api("gateway").get("/api/cards/" + pan).then().statusCode(200)
                .body("pan", equalTo(pan)).header("X-Cache", equalTo("HIT"));
    }

    static Stream<Arguments> invalidCreate() {
        List<Arguments> rows = new ArrayList<>();
        for (String field : List.of("bin", "cardholderName", "currencyCode")) {
            rows.add(Arguments.of(field, null, "blank"));
            rows.add(Arguments.of(field, "", ""));
        }
        for (String bin : List.of("40000", "4000000", "ABCDEF")) {
            rows.add(Arguments.of("bin", bin, "exactly 6 digits"));
        }
        for (String name : List.of("Ivan", "NAME1", "ИВАН")) {
            rows.add(Arguments.of("cardholderName", name, "uppercase letters"));
        }
        for (String currency : List.of("64", "6430")) {
            rows.add(Arguments.of("currencyCode", currency, "exactly 3"));
        }
        rows.add(Arguments.of("currencyCode", "RUB", "digits only"));
        rows.add(Arguments.of("dailyLimit", -1, "negative"));
        rows.add(Arguments.of("monthlyLimit", -1, "negative"));
        return rows.stream();
    }

    @ParameterizedTest(name = "{0} = {1}")
    @MethodSource("invalidCreate")
    void rejectsInvalidCard(String field, Object value, String message) {
        // given
        var body = Data.card(10000, 1000, 10000);
        body.put(field, value);
        // when
        Response response = api("gateway").body(body).post("/api/cards");
        // then
        error(response, 400, "card-management", message);
    }

    @Test
    void unknownBinCannotCreateCard() {
        // given
        var body = Data.card(10000, 1000, 10000);
        body.put("bin", "888888");
        // when
        Response response = api("gateway").body(body).post("/api/cards");
        // then
        error(response, 404, "card-management", "888888");
    }

    @ParameterizedTest
    @ValueSource(strings = {"123", "4A00000000000000", "40000000000000000"})
    void invalidPanIsRejected(String pan) {
        // given
        var request = api("gateway");
        // when
        Response response = request.get("/api/cards/" + pan);
        // then
        error(response, 400, "card-management", "PAN number must contain exactly 16 digits");
    }

    @Test
    void missingCardReturns404() {
        // given
        String pan = Data.pan();
        // when
        Response response = api("gateway").get("/api/cards/" + pan);
        // then
        error(response, 404, "card-management", pan);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "INACTIVE", "BLOCKED", "EXPIRED"})
    void patchChangesStatusLimitsAndBalance(String status) {
        // given
        String pan = (String) createCard().get("pan");
        var body = Map.of("status", status, "dailyLimit", 0, "monthlyLimit", 0, "availableBalance", 0);
        // when
        Response response = api("gateway").body(body).patch("/api/cards/" + pan);
        // then
        response.then().statusCode(200).body("pan", equalTo(pan)).body("status", equalTo(status))
                .body("dailyLimit", equalTo(0)).body("monthlyLimit", equalTo(0)).body("availableBalance", equalTo(0));
        api("gateway").get("/api/cards/" + pan).then().statusCode(200).body("status", equalTo(status));
    }

    @ParameterizedTest
    @CsvSource({"dailyLimit,-1,negative", "monthlyLimit,-1,negative", "dailyLimit,100001,larger"})
    void patchRejectsInvalidLimits(String field, int value, String message) {
        // given
        String pan = (String) createCard().get("pan");
        // when
        Response response = api("gateway").body(Map.of(field, value)).patch("/api/cards/" + pan);
        // then
        error(response, 400, "card-management", message);
        balance(pan, 10000);
    }

    @Test
    void patchMissingCardReturns404() {
        // given
        String pan = Data.pan();
        // when
        Response response = api("gateway").body(Map.of("status", "BLOCKED")).patch("/api/cards/" + pan);
        // then
        error(response, 404, "card-management", pan);
    }

    @Test
    void emptyPatchPreservesCard() {
        // given
        var card = createCard();
        // when
        Response response = api("gateway").body(Map.of()).patch("/api/cards/" + card.get("pan"));
        // then
        response.then().statusCode(200).body("id", equalTo(card.get("id")))
                .body("status", equalTo("ACTIVE")).body("availableBalance", equalTo(10000));
    }

    @Test
    void deleteHidesCardAndRepeatedDeleteReturns404() {
        // given
        String pan = (String) createCard().get("pan");
        // when
        Response response = api("gateway").delete("/api/cards/" + pan);
        // then
        response.then().statusCode(204).body(isEmptyString());
        error(api("gateway").get("/api/cards/" + pan), 404, "card-management", pan);
        error(api("gateway").delete("/api/cards/" + pan), 404, "card-management", pan);
    }

    @Test
    void knownDeleteLeavesCachedCard() {
        // given, D03: кэш очищается для 200/201, но не для 204.
        String pan = (String) createCard().get("pan");
        api("gateway").get("/api/cards/" + pan).then().statusCode(200).body("pan", equalTo(pan));
        // when
        Response response = api("gateway").delete("/api/cards/" + pan);
        // then
        response.then().statusCode(204).body(isEmptyString());
        api("gateway").get("/api/cards/" + pan).then().statusCode(200).header("X-Cache", equalTo("HIT"))
                .body("pan", equalTo(pan));
        error(api("cms").get("/api/cards/" + pan), 404, "card-management", pan);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void generateCreatesRequestedNumber(int count) {
        // given
        var body = Map.of("count", count, "bins", List.of("400001"));
        // when
        Response response = api("gateway").body(body).post("/api/cards/generate");
        // then
        response.then().statusCode(201).body("generated", equalTo(count)).body("cards", hasSize(count))
                .body("cards.bin", everyItem(equalTo("400001")))
                .body("cards.pan", everyItem(matchesPattern("400001\\d{10}")));
    }

    static Stream<Arguments> invalidGenerate() {
        return Stream.of(Arguments.of(0, List.of("400000"), "1"),
                Arguments.of(10001, List.of("400000"), "10000"),
                Arguments.of(1, List.of(), "empty"), Arguments.of(1, null, "empty"),
                Arguments.of(1, List.of("12345"), "6 digits"));
    }

    @ParameterizedTest
    @MethodSource("invalidGenerate")
    void generateRejectsInvalidInput(int count, List<String> bins, String message) {
        // given
        var body = new LinkedHashMap<String, Object>();
        body.put("count", count);
        body.put("bins", bins);
        // when
        Response response = api("gateway").body(body).post("/api/cards/generate");
        // then
        error(response, 400, "card-management", message);
    }

    @Test
    void bulkUpdateByPan() {
        // given
        String pan = (String) createCard().get("pan");
        // when
        Response response = api("gateway").body(Map.of("pans", List.of(pan), "status", "BLOCKED"))
                .post("/api/cards/bulk-update");
        // then
        response.then().statusCode(200).body("updated", equalTo(1));
        api("cms").get("/api/cards/" + pan).then().statusCode(200).body("status", equalTo("BLOCKED"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void bulkUpdateRequiresExactlyOneSelector(boolean both) {
        // given
        var body = new LinkedHashMap<String, Object>();
        body.put("status", "BLOCKED");
        if (both) {
            body.put("pans", List.of(Data.pan()));
            body.put("bins", List.of("400000"));
        }
        // when
        Response response = api("gateway").body(body).post("/api/cards/bulk-update");
        // then
        error(response, 400, "card-management", both ? "Only one" : "Either");
    }

    @ParameterizedTest
    @CsvSource({"limit,0,400,greater than 0", "limit,-1,400,greater than 0",
            "limit,10001,413,10000", "offset,-1,400,negative", "bin,40000,400,6 digits",
            "issuerId,lowercase,400,match", "issuerId,ABCDEFGHIJK,400,10"})
    void listValidatesFilters(String field, String value, int status, String message) {
        // given
        var request = api("gateway").queryParam(field, value);
        // when
        Response response = request.get("/api/cards");
        // then
        error(response, status, "card-management", message);
    }

    @Test
    void cardFiltersAndPaginationUseKnownData() {
        // given
        var card = createCard();
        String start = (String) card.get("createdAt");
        // when
        Response response = api("gateway").queryParams(Map.of("bin", "400000", "status", "ACTIVE",
                        "issuerId", "ISS001", "startDate", start, "limit", 1, "offset", 0))
                .get("/api/cards");
        // then
        response.then().statusCode(200).body("total", greaterThanOrEqualTo(1)).body("cards", hasSize(1))
                .body("cards[0].pan", equalTo(card.get("pan")));
        api("gateway").queryParams(Map.of("bin", "888888", "limit", 10000, "offset", 1))
                .get("/api/cards").then().statusCode(200).body("total", equalTo(0)).body("cards", empty());
        api("gateway").queryParams(Map.of("startDate", "2000-01-01T00:00:00Z",
                        "endDate", "2000-01-02T00:00:00Z")).get("/api/cards").then().statusCode(200)
                .body("total", equalTo(0)).body("cards", empty());
    }
    static Stream<Integer> cardPairwiseRows() {
        return java.util.stream.IntStream.range(0, 16).boxed();
    }

    @ParameterizedTest(name = "фильтры карт, строка {0}")
    @MethodSource("cardPairwiseRows")
    void cardFiltersHavePairwiseCoverage(int row) {
        // given
        createCard();
        createCard(10000, 10000, 100000, "BLOCKED");
        String from = java.time.Instant.now().minusSeconds(1).toString();
        String to = java.time.Instant.now().plusSeconds(1).toString();
        String[] fields = {"status", "bin", "issuerId", "startDate", "endDate", "limit", "offset"};
        Object[] values = {"BLOCKED", "400000", "ISS001", from, to, 1, 1};
        Map<String, Object> query = new LinkedHashMap<>();
        for (int column = 0; column < fields.length; column++) {
            if (Integer.bitCount(row & (column + 1)) % 2 == 1) {
                query.put(fields[column], values[column]);
            }
        }
        Response all = api("cms").queryParam("limit", 10000).get("/api/cards");
        all.then().statusCode(200).body("cards", notNullValue());
        List<Map<String, Object>> snapshot = all.jsonPath().getList("cards");
        org.hamcrest.MatcherAssert.assertThat(snapshot.size(), equalTo(all.<Integer>path("total")));
        List<String> expected = snapshot.stream().filter(card -> cardMatches(card, query))
                .map(card -> (String) card.get("id")).toList();
        int size = Math.min((int) query.getOrDefault("limit", 10),
                Math.max(0, expected.size() - (int) query.getOrDefault("offset", 0)));
        // when
        Response response = api("gateway").queryParams(query).get("/api/cards");
        // then
        response.then().statusCode(200).body("total", equalTo(expected.size())).body("cards", hasSize(size));
        List<String> actual = response.path("cards.id");
        org.hamcrest.MatcherAssert.assertThat(expected, hasItems(actual.toArray(String[]::new)));
    }

    private static boolean cardMatches(Map<String, Object> card, Map<String, Object> query) {
        for (String field : List.of("status", "bin", "issuerId")) {
            if (query.containsKey(field) && !query.get(field).equals(card.get(field))) {
                return false;
            }
        }
        var created = java.time.Instant.parse((String) card.get("createdAt"));
        return (!query.containsKey("startDate")
                || !created.isBefore(java.time.Instant.parse((String) query.get("startDate"))))
                && (!query.containsKey("endDate")
                || !created.isAfter(java.time.Instant.parse((String) query.get("endDate"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"?status=UNKNOWN", "?startDate=not-date", "?endDate=not-date", "?offset=abc"})
    void knownMalformedQueryReturns500(String query) {
        // given, D12: общий обработчик CMS превращает ошибки преобразования в 500.
        var request = api("cms");
        // when
        Response response = request.get("/api/cards" + query);
        // then
        error(response, 500, "card-management", "");
        response.then().body("error", containsString("Mismatch"));
    }

    @Test
    void knownInvalidPatchStatusReturns500() {
        // given, D12: ошибка JSON также попадает в общий обработчик CMS.
        String pan = (String) createCard().get("pan");
        // when
        Response response = api("cms").body(Map.of("status", "UNKNOWN")).patch("/api/cards/" + pan);
        // then
        error(response, 500, "card-management", "UNKNOWN");
        response.then().body("error", equalTo("HttpMessageNotReadableException"));
    }

    @Test
    void bulkUpdateByBinTouchesOnlyOwnCards() {
        // given, отдельный BIN создаётся по HTTP и не используется другими тестами.
        String bin = "9" + Data.digits(5);
        String issuer = "ISS" + Data.digits(3);
        api("cms").body(Map.of("bin", bin, "issuerId", issuer)).post("/api/bins").then().statusCode(201)
                .body("bin", equalTo(bin)).body("issuerId", equalTo(issuer));
        var body = Data.card(10000, 1000, 10000);
        body.put("bin", bin);
        String pan = api("gateway").body(body).post("/api/cards").then().statusCode(201)
                .body("bin", equalTo(bin)).extract().path("pan");
        // when
        Response response = api("gateway").body(Map.of("bins", List.of(bin), "status", "BLOCKED"))
                .post("/api/cards/bulk-update");
        // then
        response.then().statusCode(200).body("updated", equalTo(1));
        api("gateway").get("/api/cards/" + pan).then().statusCode(200)
                .body("status", equalTo("BLOCKED")).body("issuerId", equalTo(issuer));
    }

    @Test
    void generateRejectsUnknownBin() {
        // given
        var body = Map.of("count", 1, "bins", List.of("888888"));
        // when
        Response response = api("gateway").body(body).post("/api/cards/generate");
        // then
        error(response, 404, "card-management", "888888");
    }

}
