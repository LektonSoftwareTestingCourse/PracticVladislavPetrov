package com.processing.api;

import com.processing.api.support.Api;
import io.restassured.response.Response;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.Matchers.*;

// Основание: BinLookupController. Справочник неизменяемый, постоянные BIN являются его входными классами.
class BinLookupApiTest extends Api {
    @ParameterizedTest
    @CsvSource({"400000,ISS001", "400001,ISS002", "400002,ISS003", "400003,ISS004", "400004,ISS005"})
    void knownBinReturnsIssuer(String bin, String issuer) {
        // given
        var request = api("bin");
        // when
        Response response = request.get("/api/bin/" + bin);
        // then
        response.then().statusCode(200).body("bin", equalTo(bin)).body("issuerId", equalTo(issuer))
                .body("issuerName", startsWith("Test Bank "));
    }

    @ParameterizedTest
    @CsvSource({"-1,false,200", "0,false,200", "1,false,200", "-1,true,500", "0,true,500", "1,true,500"})
    void delayAndFailureParametersAreCombined(int delay, boolean fail, int status) {
        // given
        var request = api("bin").queryParam("delay", delay).queryParam("fail", fail);
        // when
        Response response = request.get("/api/bin/400000");
        // then
        response.then().statusCode(status);
        if (fail) {
            response.then().body(isEmptyString());
        } else {
            response.then().body("bin", equalTo("400000")).body("issuerId", equalTo("ISS001"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"999999", "abc"})
    void absentBinReturnsEmpty404(String bin) {
        // given
        var request = api("bin");
        // when
        Response response = request.get("/api/bin/" + bin);
        // then
        response.then().statusCode(404).body(isEmptyString());
    }

    @ParameterizedTest
    @CsvSource({"delay,wrong", "fail,wrong"})
    void invalidControlParameterReturns400(String parameter, String value) {
        // given
        var request = api("bin").queryParam(parameter, value);
        // when
        Response response = request.get("/api/bin/400000");
        // then
        response.then().statusCode(400).body("error", equalTo("Bad Request"))
                .body("path", equalTo("/api/bin/400000"));
    }
}
