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
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.hamcrest.Matchers.*;

// Основание: CardController.reserve/rollback, Reservation.startRollback, AuthServiceImpl.rollback.
class ReservationApiTest extends Api {
    @Test
    void reserveAndRollbackRestoreBalance() {
        // given
        String pan = (String) createCard().get("pan");
        String rrn = Data.digits(12);
        var body = Map.of("pan", pan, "rrn", rrn, "amount", 100);
        // when
        Response reserved = api("gateway").body(body).post("/api/cards/" + pan + "/reserve");
        Response rolledBack = api("gateway").body(body).post("/api/cards/" + pan + "/rollback");
        // then
        reserved.then().statusCode(200).body("pan", equalTo(pan)).body("availableBalance", equalTo(9900));
        rolledBack.then().statusCode(200).body("pan", equalTo(pan)).body("availableBalance", equalTo(10000));
        balance(pan, 10000);
    }

    @ParameterizedTest
    @ValueSource(ints = {100, 101})
    void repeatedReservationConflictsEvenWithDifferentAmount(int secondAmount) {
        // given
        String pan = (String) createCard().get("pan");
        String rrn = Data.digits(12);
        api("gateway").body(Map.of("pan", pan, "rrn", rrn, "amount", 100)).post("/api/cards/" + pan + "/reserve")
                .then().statusCode(200).body("availableBalance", equalTo(9900));
        // when
        Response response = api("gateway").body(Map.of("pan", pan, "rrn", rrn, "amount", secondAmount))
                .post("/api/cards/" + pan + "/reserve");
        // then
        error(response, 409, "card-management", rrn);
        balance(pan, 9900);
    }

    @Test
    void repeatedRollbackDoesNotIncreaseBalanceTwice() {
        // given
        String pan = (String) createCard().get("pan");
        var body = Map.of("pan", pan, "rrn", Data.digits(12), "amount", 100);
        api("gateway").body(body).post("/api/cards/" + pan + "/reserve")
                .then().statusCode(200).body("availableBalance", equalTo(9900));
        api("gateway").body(body).post("/api/cards/" + pan + "/rollback")
                .then().statusCode(200).body("availableBalance", equalTo(10000));
        // when
        Response response = api("gateway").body(body).post("/api/cards/" + pan + "/rollback");
        // then
        error(response, 409, "card-management", (String) body.get("rrn"));
        balance(pan, 10000);
    }

    @ParameterizedTest
    @CsvSource({"ACTIVE,10001,402,Not enough funds", "BLOCKED,100,409,BLOCKED",
            "INACTIVE,100,409,INACTIVE", "EXPIRED,100,409,EXPIRED"})
    void reserveRejectsFundsOrStatus(String state, int amount, int status, String message) {
        // given
        String pan = (String) createCard(10000, 10000, 100000, state).get("pan");
        // when
        Response response = api("gateway").body(Map.of("pan", pan, "rrn", Data.digits(12), "amount", amount))
                .post("/api/cards/" + pan + "/reserve");
        // then
        error(response, status, "card-management", message);
        balance(pan, 10000);
    }

    @ParameterizedTest
    @ValueSource(strings = {"reserve", "rollback"})
    void missingCardReturns404(String operation) {
        // given
        String pan = Data.pan();
        // when
        Response response = api("gateway").body(Map.of("pan", pan, "rrn", Data.digits(12), "amount", 100))
                .post("/api/cards/" + pan + "/" + operation);
        // then
        error(response, 404, "card-management", pan);
    }

    @Test
    void missingReservationReturns404() {
        // given
        String pan = (String) createCard().get("pan");
        String rrn = Data.digits(12);
        // when
        Response response = api("gateway").body(Map.of("pan", pan, "rrn", rrn, "amount", 100))
                .post("/api/cards/" + pan + "/rollback");
        // then
        error(response, 404, "card-management", rrn);
        balance(pan, 10000);
    }

    static Stream<Arguments> invalidAmountsAndRrn() {
        List<Arguments> rows = new ArrayList<>();
        for (String operation : List.of("reserve", "rollback")) {
            rows.add(Arguments.of(operation, "amount", 0, "greater than 0"));
            rows.add(Arguments.of(operation, "amount", -1, "greater than 0"));
            rows.add(Arguments.of(operation, "rrn", null, "blank"));
            rows.add(Arguments.of(operation, "rrn", "", ""));
            for (String rrn : List.of("1".repeat(11), "1".repeat(13), "A".repeat(12))) {
                rows.add(Arguments.of(operation, "rrn", rrn, "12 digits"));
            }
        }
        return rows.stream();
    }

    @ParameterizedTest
    @MethodSource("invalidAmountsAndRrn")
    void validatesReservationBody(String operation, String field, Object value, String message) {
        // given
        var body = new java.util.LinkedHashMap<String, Object>();
        body.put("amount", 100);
        body.put("pan", Data.pan());
        body.put("rrn", Data.digits(12));
        body.put(field, value);
        // when
        Response response = api("gateway").body(body).post("/api/cards/" + Data.pan() + "/" + operation);
        // then
        error(response, 400, "card-management", message);
    }

    @Test
    void authorizationRollbackReturnsDomainResponse() {
        // given
        String pan = (String) createCard().get("pan");
        String rrn = api("auth").body(Data.authorization(pan)).post("/api/internal/authorize")
                .then().statusCode(200).body("status", equalTo("APPROVED")).extract().path("rrn");
        var body = Map.of("pan", pan, "rrn", rrn, "amount", 100);
        // when
        Response response = api("auth").body(body).post("/api/internal/rollback");
        // then
        response.then().statusCode(200).body("rrn", equalTo(rrn)).body("responseCode", equalTo("00"))
                .body("status", equalTo("APPROVED")).body("declineReason", nullValue());
        declined(api("auth").body(body).post("/api/internal/rollback"), 409, "05", "ALREADY_ROLLED_BACK");
        balance(pan, 10000);
    }

    @Test
    void authorizationRollbackOfUnknownReservationReturns404() {
        // given
        String pan = (String) createCard().get("pan");
        var body = Map.of("pan", pan, "rrn", Data.digits(12), "amount", 100);
        // when
        Response response = api("auth").body(body).post("/api/internal/rollback");
        // then
        declined(response, 404, "14", "TRANSACTION_NOT_FOUND");
        balance(pan, 10000);
    }

    @ParameterizedTest
    @CsvSource({"400,404,14,TRANSACTION_NOT_FOUND", "409,409,05,ALREADY_ROLLED_BACK",
            "500,503,96,SERVICE_UNAVAILABLE", "503,503,96,SERVICE_UNAVAILABLE",
            "402,503,96,ROLLBACK_FAILED"})
    void authorizationRollbackMapsDependencyFailure(int upstream, int http, String code, String reason) {
        // given
        String pan = (String) createCard().get("pan");
        fault("cms", "POST", "/api/cards/" + pan + "/rollback", upstream);
        var body = Map.of("pan", pan, "rrn", Data.digits(12), "amount", 100);
        // when
        Response response = api("auth").body(body).post("/api/internal/rollback");
        // then
        declined(response, http, code, reason);
        balance(pan, 10000);
    }

    @Test
    void knownRollbackAcceptsAmountAboveReservation() {
        // given, D06: Reservation.startRollback не сравнивает сумму возврата с резервом.
        String pan = (String) createCard().get("pan");
        String rrn = Data.digits(12);
        api("gateway").body(Map.of("pan", pan, "rrn", rrn, "amount", 100)).post("/api/cards/" + pan + "/reserve")
                .then().statusCode(200).body("availableBalance", equalTo(9900));
        // when
        Response response = api("gateway").body(Map.of("pan", pan, "rrn", rrn, "amount", 101))
                .post("/api/cards/" + pan + "/rollback");
        // then
        response.then().statusCode(200).body("availableBalance", equalTo(10001));
        balance(pan, 10001);
    }
    @Test
    void rollbackRequiresPanInsideBodyAsWellAsPath() {
        // given, D08: контроллер использует DTO с обязательным pan и для пути /cards/{pan}/rollback.
        String pan = (String) createCard().get("pan");
        var body = Map.of("amount", 100, "rrn", Data.digits(12));
        // when
        Response response = api("gateway").body(body).post("/api/cards/" + pan + "/rollback");
        // then
        error(response, 400, "card-management", "blank");
    }

    static Stream<Arguments> invalidInternalRollback() {
        return Stream.of(Arguments.of("pan", null), Arguments.of("pan", "1".repeat(15)),
                Arguments.of("pan", "1".repeat(17)), Arguments.of("pan", "A".repeat(16)),
                Arguments.of("rrn", null), Arguments.of("rrn", "1".repeat(11)),
                Arguments.of("rrn", "1".repeat(13)), Arguments.of("rrn", "A".repeat(12)),
                Arguments.of("amount", null), Arguments.of("amount", 0), Arguments.of("amount", -1));
    }

    @ParameterizedTest
    @MethodSource("invalidInternalRollback")
    void internalRollbackValidatesBody(String field, Object value) {
        // given
        var body = new java.util.LinkedHashMap<String, Object>();
        body.put("pan", Data.pan());
        body.put("rrn", Data.digits(12));
        body.put("amount", 100);
        body.put(field, value);
        // when
        Response response = api("auth").body(body).post("/api/internal/rollback");
        // then
        response.then().statusCode(400).body("error", equalTo("Bad Request"))
                .body("path", equalTo("/api/internal/rollback"));
    }

}
