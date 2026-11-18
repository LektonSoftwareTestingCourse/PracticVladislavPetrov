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
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

// Основание: TransactionFilter, TransactionSpecification, DashboardController, ChartsFilter.
class SearchApiTest extends Api {
    @ParameterizedTest
    @CsvSource({"1,0,1", "1,1,1", "2,0,2", "2,2,1", "500,0,3", "50,3,0", "50,4,0"})
    void paginationPreservesTotal(int limit, int offset, int size) {
        // given
        String pan = Data.pan();
        for (int i = 0; i < 3; i++) {
            var transaction = Data.transaction();
            transaction.put("pan", pan);
            store(transaction);
        }
        // when
        Response response = api("gateway").queryParams(Map.of("pan", pan, "limit", limit, "offset", offset))
                .get("/api/transactions/search");
        // then
        response.then().statusCode(200).body("total", equalTo(3)).body("transactions", hasSize(size))
                .body("transactions.pan", everyItem(equalTo(pan)));
    }

    static Stream<Arguments> invalidQuery() {
        return Stream.of(Arguments.of("limit", "0", "limit"), Arguments.of("limit", "501", "limit"),
                Arguments.of("limit", "-1", "limit"), Arguments.of("offset", "-1", "offset"),
                Arguments.of("limit", "abc", "limit"), Arguments.of("status", "UNKNOWN", "status"),
                Arguments.of("dateFrom", "not-date", "dateFrom"), Arguments.of("dateTo", "not-date", "dateTo"));
    }

    @ParameterizedTest
    @MethodSource("invalidQuery")
    void invalidSearchParametersHaveFieldError(String field, String value, String message) {
        // given
        var request = api("gateway").queryParam(field, value);
        // when
        Response response = request.get("/api/transactions/search");
        // then
        error(response, 400, "transaction-logger", message);
    }

    @Test
    void reversedDateRangeIsRejected() {
        // given
        var request = api("gateway").queryParams(Map.of("dateFrom", "2026-06-02", "dateTo", "2026-06-01"));
        // when
        Response response = request.get("/api/transactions/search");
        // then, D07: ошибка уровня объекта теряется при сборке сообщения из fieldErrors.
        error(response, 400, "transaction-logger", "");
        response.then().body("error", equalTo("Validation error")).body("message", equalTo(""));
    }

    static Stream<Integer> pairwiseRows() {
        return IntStream.range(0, 16).boxed();
    }

    @ParameterizedTest(name = "попарная строка {0}")
    @MethodSource("pairwiseRows")
    void allSearchFiltersHavePairwiseCoverage(int row) {
        // given, 16 двоичных строк: каждый столбец является чётностью row & номер столбца.
        String pan = Data.pan();
        String merchant = Data.merchant();
        List<Map<String, Object>> records = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            var record = Data.transaction();
            record.put("pan", pan);
            record.put("merchantId", i < 2 ? merchant : Data.merchant());
            record.put("status", i == 1 || i == 2 ? "DECLINED" : "APPROVED");
            record.put("declineReason", i == 1 ? "INSUFFICIENT FUNDS" : i == 2 ? "CARD EXPIRED" : null);
            record.put("issuerId", i == 2 ? "ISS002" : "ISS001");
            record.put("mcc", i == 2 ? "5812" : "5411");
            record.put("transmissionDateTime", switch (i) {
                case 0 -> "2026-05-31T23:59:59Z";
                case 1 -> "2026-06-01T00:00:00Z";
                case 2 -> "2026-06-01T23:59:59Z";
                default -> "2026-06-02T00:00:00Z";
            });
            store(record);
            records.add(record);
        }
        Map<String, Object> query = new LinkedHashMap<>();
        String[] fields = {"status", "dateFrom", "dateTo", "merchantId", "issuerId", "mcc", "declineReason",
                "limit", "offset", "pan"};
        Object[] values = {"DECLINED", "2026-06-01", "2026-06-01", merchant, "ISS001", "5411", "funds", 1, 1, pan};
        for (int column = 0; column < fields.length; column++) {
            if (Integer.bitCount(row & (column + 1)) % 2 == 1) {
                query.put(fields[column], values[column]);
            }
        }
        // Снимок по HTTP нужен и для строк без PAN-фильтра.
        List<Map<String, Object>> snapshot = new ArrayList<>();
        int offset = 0;
        while (true) {
            Response page = api("gateway").queryParams(Map.of("limit", 500, "offset", offset))
                    .get("/api/transactions/search");
            page.then().statusCode(200).body("transactions", notNullValue());
            snapshot.addAll(page.jsonPath().getList("transactions"));
            offset += 500;
            if (offset >= page.<Integer>path("total")) {
                break;
            }
        }
        List<String> expected = snapshot.stream().filter(record -> matches(record, query))
                .map(record -> (String) record.get("id")).toList();
        int size = Math.min((int) query.getOrDefault("limit", 50),
                Math.max(0, expected.size() - (int) query.getOrDefault("offset", 0)));
        // when
        Response response = api("gateway").queryParams(query).get("/api/transactions/search");
        // then
        response.then().statusCode(200).body("total", equalTo(expected.size()))
                .body("transactions", hasSize(size));
        List<String> actual = response.path("transactions.id");
        assertThat(expected, hasItems(actual.toArray(String[]::new)));
    }

    private static boolean matches(Map<String, Object> record, Map<String, Object> query) {
        for (String field : List.of("pan", "status", "merchantId", "issuerId", "mcc")) {
            if (query.containsKey(field) && !query.get(field).equals(record.get(field))) {
                return false;
            }
        }
        String day = ((String) record.get("transmissionDateTime")).substring(0, 10);
        return (!query.containsKey("dateFrom") || day.compareTo((String) query.get("dateFrom")) >= 0)
                && (!query.containsKey("dateTo") || day.compareTo((String) query.get("dateTo")) <= 0)
                && (!query.containsKey("declineReason")
                || String.valueOf(record.get("declineReason")).toLowerCase().contains("funds"));
    }

    @Test
    void exportHasCsvHeaderAndIgnoresPagination() {
        // given
        var transaction = Data.transaction();
        store(transaction);
        // when
        Response response = api("gateway").accept("text/csv").queryParams(Map.of("pan", transaction.get("pan"),
                "limit", 1, "offset", 99)).get("/api/transactions/export");
        // then
        response.then().statusCode(200).contentType("text/csv")
                .header("Content-Disposition", equalTo("attachment; filename=\"transactions.csv\""))
                .body(containsString((String) transaction.get("pan")))
                .body(containsString((String) transaction.get("id")));
    }

    @Test
    void emptySearchAndExportContainNoRecords() {
        // given
        String pan = Data.pan();
        // when
        Response response = api("gateway").queryParam("pan", pan).get("/api/transactions/search");
        // then
        response.then().statusCode(200).body("total", equalTo(0)).body("transactions", empty());
        api("gateway").accept("text/csv").queryParam("pan", pan).get("/api/transactions/export").then()
                .statusCode(200).body(not(containsString(pan)));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 500})
    void dashboardRecentRespectsLimit(int limit) {
        // given
        var transaction = Data.transaction();
        transaction.put("createdAt", java.time.Instant.now().plus(java.time.Duration.ofDays(50000)).toString());
        store(transaction);
        // when
        Response response = api("gateway").queryParam("limit", limit).get("/api/dashboard/recent");
        // then
        response.then().statusCode(200).body("size()", allOf(greaterThan(0), lessThanOrEqualTo(limit)));
        if (limit == 1) {
            response.then().body("[0].id", equalTo(transaction.get("id")));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 501})
    void dashboardRecentRejectsInvalidLimit(int limit) {
        // given
        var request = api("gateway").queryParam("limit", limit);
        // when
        Response response = request.get("/api/dashboard/recent");
        // then
        error(response, 400, "transaction-logger", "limit");
    }

    @Test
    void dashboardStatsHaveConsistentCounters() {
        // given
        var transaction = Data.transaction();
        store(transaction);
        // when
        Response response = api("gateway").get("/api/dashboard/stats");
        // then
        response.then().statusCode(200).body("totalTransactions", greaterThan(0))
                .body("approvalRate", allOf(greaterThanOrEqualTo(0f), lessThanOrEqualTo(1f)))
                .body("totalAmount", greaterThanOrEqualTo(100)).body("averageAmount", greaterThanOrEqualTo(0))
                .body("avgProcessingTimeMs", greaterThanOrEqualTo(0f))
                .body("transactionsPerMinute", greaterThanOrEqualTo(1));
        assertThat(response.<Integer>path("approvedCount") + response.<Integer>path("declinedCount"),
                equalTo(response.<Integer>path("totalTransactions")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"hour", "day"})
    void chartFiltersByHalfOpenCreatedAtRange(String granularity) {
        // given
        var transaction = Data.transaction();
        transaction.put("createdAt", "2050-01-01T00:00:00Z");
        store(transaction);
        // when
        Response response = api("gateway").queryParams(Map.of("granularity", granularity,
                "from", "2050-01-01T00:00:00Z", "to", "2050-01-01T01:00:00Z"))
                .get("/api/dashboard/charts");
        // then
        response.then().statusCode(200).body("size()", equalTo(1)).body("[0].total", greaterThanOrEqualTo(1))
                .body("[0].timestamp", equalTo("2050-01-01T00:00:00Z"));
        api("gateway").queryParams(Map.of("from", "2049-12-31T23:00:00Z", "to", "2050-01-01T00:00:00Z"))
                .get("/api/dashboard/charts").then().statusCode(200).body("$", empty());
    }

    @Test
    void chartRejectsInvalidGranularity() {
        // given
        var request = api("gateway").queryParam("granularity", "week");
        // when
        Response response = request.get("/api/dashboard/charts");
        // then
        error(response, 400, "transaction-logger", "granularity must be hour or day");
    }
}
