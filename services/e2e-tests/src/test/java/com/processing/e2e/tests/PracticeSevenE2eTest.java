package com.processing.e2e.tests;

import io.qameta.allure.Link;
import io.restassured.config.HttpClientConfig;
import io.restassured.config.JsonConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.awaitility.core.ConditionTimeoutException;
import org.testng.Reporter;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;
import org.testng.asserts.SoftAssert;

import java.math.BigDecimal;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

import static io.restassured.RestAssured.given;
import static io.restassured.path.json.config.JsonPathConfig.NumberReturnType.BIG_DECIMAL;
import static org.awaitility.Awaitility.await;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertTrue;

public class PracticeSevenE2eTest {
    private static final String E2E_REPORT =
            "https://github.com/LektonSoftwareTestingCourse/PracticBogdanKozlov/blob/258720b"
                    + "/docs/practice-7/e2e-report.md#";
    private static final String GATEWAY = System.getProperty("e2e.gateway.url", "http://127.0.0.1:8080");
    private static final String JDBC = System.getProperty("e2e.jdbc.url", "jdbc:postgresql://127.0.0.1:5432/smp_db");
    private static final Duration LOG_TIMEOUT = Duration.ofSeconds(5);
    private static final AtomicInteger NEXT_STAN = new AtomicInteger(ThreadLocalRandom.current().nextInt(1_000_000));
    private static final RestAssuredConfig HTTP = RestAssuredConfig.config()
            .httpClient(HttpClientConfig.httpClientConfig()
                    .setParam("http.connection.timeout", 2000)
                    .setParam("http.socket.timeout", 20000))
            .jsonConfig(JsonConfig.jsonConfig().numberReturnType(BIG_DECIMAL));

    @BeforeClass(alwaysRun = true)
    public void waitForGateway() {
        await().alias("Gateway and its HTTP dependencies").atMost(Duration.ofSeconds(90))
                .pollInterval(Duration.ofSeconds(1)).ignoreExceptions()
                .until(() -> gateway().get("/health").statusCode() == 200);
    }

    @Link(name = "SC-001", url = E2E_REPORT + "sc-001-покупка-approved")
    @Test(groups = "practice7-business", description = "SC-001: approved purchase and its reservation")
    public void approvesPurchaseAndReservesExactAmount() throws SQLException {
        String pan = createCard(10_000, 50_000, 500_000);
        Purchase purchase = purchase(pan, 1_500);
        SoftAssert checks = new SoftAssert();

        checkDecision(checks, purchase, "APPROVED", "00", null);
        checkState(checks, pan, 8_500, List.of(reservation(purchase, "RESERVED")), 0);
        checks.assertEquals(limitUsage(pan), List.of("1500:1500"), "data: approved amount in limit_usage");
        checkLogger(checks, purchase, "APPROVED", null);
        checkNotification(checks, purchase, "CardServiceReserveEvent");
        checks.assertAll();
    }

    @Link(name = "SC-002", url = E2E_REPORT + "sc-002-недостаточно-средств")
    @Test(groups = "practice7-business", description = "SC-002: insufficient funds")
    public void declinesInsufficientFundsWithoutReserve() throws SQLException {
        String pan = createCard(1_000, 50_000, 500_000);
        Purchase purchase = purchase(pan, 1_500);
        SoftAssert checks = new SoftAssert();

        checkDecision(checks, purchase, "DECLINED", "51", "INSUFFICIENT_FUNDS");
        checkState(checks, pan, 1_000, List.of(), 0);
        checks.assertEquals(limitUsage(pan), List.of(), "data: no limit charge for insufficient funds");
        checkLogger(checks, purchase, "DECLINED", "INSUFFICIENT_FUNDS");
        checks.assertAll();
    }

    @Link(name = "SC-003", url = E2E_REPORT + "sc-003-превышение-накопленного-дневного-лимита")
    @Test(groups = "practice7-business", description = "SC-003: cumulative daily limit")
    public void declinesOverLimitWithoutChangingCounters() throws SQLException {
        String pan = createCard(10_000, 2_000, 20_000);
        Instant time = Instant.now();
        Purchase first = purchase(pan, 1_000, time);
        assertEquals(first.body().get("responseCode"), "00", "precondition: first purchase " + first);
        List<String> before = limitUsage(pan);
        Purchase rejected = purchase(pan, 1_500, time);
        SoftAssert checks = new SoftAssert();

        checkDecision(checks, first, "APPROVED", "00", null);
        checkDecision(checks, rejected, "DECLINED", "61", "EXCEEDS_AMOUNT_LIMIT");
        checkState(checks, pan, 9_000, List.of(reservation(first, "RESERVED")), 0);
        checks.assertEquals(before, List.of("1000:1000"), "data: limit_usage after the first purchase");
        checks.assertEquals(limitUsage(pan), before, "data: daily and monthly counters after decline");
        checkLogger(checks, first, "APPROVED", null);
        checkLogger(checks, rejected, "DECLINED", "EXCEEDS_AMOUNT_LIMIT");
        checks.assertAll();
    }

    @Link(name = "SC-004", url = E2E_REPORT + "sc-004-возврат-и-повтор-по-тому-же-rrn")
    @Test(groups = "practice7-business", description = "SC-004: rollback and retry using the same RRN")
    public void restoresBalanceExactlyOnce() throws SQLException {
        String pan = createCard(10_000, 50_000, 500_000);
        Purchase purchase = purchase(pan, 1_500);
        assertTrue(purchase.rrn() != null && purchase.rrn().matches("[0-9]{12}"),
                "precondition: a rollback needs the purchase RRN " + purchase);
        SoftAssert checks = new SoftAssert();

        checkDecision(checks, purchase, "APPROVED", "00", null);
        checkState(checks, pan, 8_500, List.of(reservation(purchase, "RESERVED")), 0);
        Response first = rollback(purchase);
        Reporter.log("rollback first: " + first.statusCode() + " " + first.asString(), true);
        checks.assertEquals(first.statusCode(), 200, "response: first rollback");
        checkState(checks, pan, 10_000, List.of(reservation(purchase, "ROLLED_BACK")), 1);

        Response retry = rollback(purchase);
        Reporter.log("rollback retry: " + retry.statusCode() + " " + retry.asString(), true);
        checks.assertEquals(retry.statusCode(), 409, "response: repeated rollback");
        checkState(checks, pan, 10_000, List.of(reservation(purchase, "ROLLED_BACK")), 1);
        checkLogger(checks, purchase, "APPROVED", null);
        checkNotification(checks, purchase, "CardServiceRollbackEvent");
        checks.assertAll();
    }

    @Link(name = "SC-005", url = E2E_REPORT + "sc-005-недоступность-rabbitmq-при-публикации")
    @Test(groups = "practice7-broker-down", description = "SC-005: publish fails while RabbitMQ is stopped")
    public void rollsBackWhenBrokerIsUnavailable() throws SQLException {
        String pan = createCard(10_000, 50_000, 500_000);
        Purchase purchase = purchase(pan, 1_500);
        SoftAssert checks = new SoftAssert();

        checkDecision(checks, purchase, "DECLINED", "96", "System error");
        List<String> reservations = reservations(pan);
        checks.assertEquals(reservations.size(), 1, "data: one reservation was made before publish");
        checks.assertTrue(reservations.stream().allMatch(row -> row.endsWith(":1500:ROLLED_BACK")),
                "data: the reservation was compensated " + reservations);
        checkState(checks, pan, 10_000, reservations, 1);
        List<String> outbox = rows("""
                SELECT payload::jsonb ->> 'rrn' FROM outbox_event
                 WHERE payload::jsonb ->> 'pan' = ? AND payload::jsonb ->> 'type' = 'CARD_SERVICE_ROLLBACK'
                """, pan);
        Reporter.log("rollback outbox pan=" + pan + " rrn=" + outbox, true);
        checks.assertEquals(outbox.size(), 1, "async: one rollback event queued in the outbox");
        checkEventually(checks, "no Logger row for " + purchase.stan(), () ->
                await().during(LOG_TIMEOUT).atMost(LOG_TIMEOUT.plusSeconds(2))
                        .pollInterval(Duration.ofMillis(200))
                        .untilAsserted(() -> assertTrue(loggerRows(purchase).isEmpty(), "async: unexpected transaction")));
        checks.assertAll();
    }

    private static RequestSpecification gateway() {
        return given().config(HTTP).baseUri(GATEWAY);
    }

    private static String createCard(int balance, int daily, int monthly) {
        Response response = gateway().contentType("application/json")
                .body(Map.of("bin", "400000", "cardholderName", "PRACTICE E TWO E",
                        "currencyCode", "643", "initialBalance", balance, "dailyLimit", daily, "monthlyLimit", monthly))
                .post("/api/cards");
        assertEquals(response.statusCode(), 201, "create card: " + response.asString());
        String pan = response.jsonPath().getString("pan");
        assertNotNull(pan, "create card: PAN");
        assertEquals(response.jsonPath().getString("status"), "ACTIVE", "create card: status");
        return pan;
    }

    private static Purchase purchase(String pan, int amount) {
        return purchase(pan, amount, Instant.now());
    }

    private static Purchase purchase(String pan, int amount, Instant time) {
        String stan = String.format(Locale.ROOT, "%06d", NEXT_STAN.getAndUpdate(value -> (value + 1) % 1_000_000));
        String terminal = "E" + UUID.randomUUID().toString().substring(0, 7).toUpperCase(Locale.ROOT);
        Response response = gateway().contentType("application/json")
                .body(Map.ofEntries(Map.entry("mti", "0100"), Map.entry("pan", pan), Map.entry("stan", stan),
                        Map.entry("terminalId", terminal), Map.entry("amount", amount), Map.entry("currencyCode", "643"),
                        Map.entry("processingCode", "000000"), Map.entry("transmissionDateTime", time.toString()),
                        Map.entry("merchantId", "MERCH0000000001"), Map.entry("mcc", "5411"),
                        Map.entry("acquirerId", "ACQ001")))
                .post("/api/transactions");
        Reporter.log("purchase pan=" + pan + " stan=" + stan + " terminal=" + terminal + " amount=" + amount
                + " time=" + time + " -> " + response.statusCode() + " " + response.asString(), true);
        assertEquals(response.statusCode(), 200, "purchase HTTP status: " + response.asString());
        return new Purchase(pan, stan, terminal, amount, response.jsonPath().getMap(""));
    }

    private static Response rollback(Purchase purchase) {
        return gateway().contentType("application/json")
                .body(Map.of("rrn", purchase.rrn(), "pan", purchase.pan(), "amount", purchase.amount()))
                .post("/api/cards/{pan}/rollback", purchase.pan());
    }

    private static void checkDecision(SoftAssert checks, Purchase purchase, String status, String code, String reason) {
        Map<String, Object> body = purchase.body();
        checks.assertEquals(body.get("stan"), purchase.stan(), "response: STAN");
        checks.assertEquals(body.get("responseCode"), code, "response: ISO code for " + purchase.stan());
        checks.assertEquals(body.get("status"), status, "response: status");
        checks.assertEquals(body.get("declineReason"), reason, "response: reason");
        if ("APPROVED".equals(status)) {
            checks.assertTrue(String.valueOf(purchase.rrn()).matches("[0-9]{12}"), "response: 12-digit RRN");
            checks.assertTrue(String.valueOf(body.get("authCode")).matches("[A-Z0-9]{6}"), "response: auth code");
        } else {
            checks.assertNull(purchase.rrn(), "response: no RRN for a decline");
            checks.assertNull(body.get("authCode"), "response: no auth code for a decline");
        }
    }

    private static void checkState(SoftAssert checks, String pan, int expectedBalance,
                                   List<String> expectedReservations, int expectedRollbacks) throws SQLException {
        // A distinct query key avoids the Gateway's cached GET after an internal reserve.
        Response card = gateway().queryParam("probe", UUID.randomUUID().toString()).get("/api/cards/{pan}", pan);
        assertEquals(card.statusCode(), 200, "read card: " + card.asString());
        String balance = card.jsonPath().getString("availableBalance");
        List<String> dbBalance = rows("SELECT available_balance FROM cards WHERE pan = ?", pan);
        List<String> reserves = reservations(pan);
        List<String> rollbacks = rows("""
                SELECT concat_ws(':', rrn, rollback_amount) FROM reservation_rollbacks WHERE pan = ? ORDER BY created_at
                """, pan);
        Reporter.log("state pan=" + pan + " availableBalance=" + balance + " dbBalance=" + dbBalance
                + " reservations=" + reserves + " rollbacks=" + rollbacks, true);
        checks.assertEquals(new BigDecimal(balance).compareTo(BigDecimal.valueOf(expectedBalance)), 0,
                "data: Gateway availableBalance " + balance + " expected " + expectedBalance);
        checks.assertEquals(dbBalance.size(), 1, "data: card row count");
        if (dbBalance.size() == 1) {
            checks.assertEquals(new BigDecimal(dbBalance.getFirst()).compareTo(BigDecimal.valueOf(expectedBalance)), 0,
                    "data: DB available_balance " + dbBalance + " expected " + expectedBalance);
        }
        checks.assertEquals(reserves, expectedReservations, "data: reservations");
        checks.assertEquals(rollbacks.size(), expectedRollbacks, "data: rollback row count");
    }

    private static String reservation(Purchase purchase, String status) {
        return purchase.rrn() + ":" + purchase.amount() + ":" + status;
    }

    private static List<String> reservations(String pan) throws SQLException {
        return rows("""
                SELECT concat_ws(':', rrn, reservation_amount, status) FROM reservations WHERE pan = ? ORDER BY created_at
                """, pan);
    }

    private static List<String> limitUsage(String pan) throws SQLException {
        List<String> usage = rows("""
                SELECT concat_ws(':', trim_scale(daily_amount), trim_scale(monthly_amount))
                  FROM limit_usage WHERE pan = ? ORDER BY usage_date
                """, pan);
        Reporter.log("limit_usage pan=" + pan + " daily:monthly=" + usage, true);
        return usage;
    }

    private static List<String> rows(String sql, String pan) throws SQLException {
        try (var connection = DriverManager.getConnection(JDBC,
                System.getenv().getOrDefault("E2E_DB_USER", "smp_user"),
                System.getenv().getOrDefault("E2E_DB_PASSWORD", "smp_password"));
             var statement = connection.prepareStatement(sql)) {
            connection.setReadOnly(true);
            statement.setQueryTimeout(3);
            statement.setString(1, pan);
            try (var result = statement.executeQuery()) {
                List<String> rows = new ArrayList<>();
                while (result.next()) {
                    rows.add(result.getString(1));
                }
                return rows;
            }
        }
    }

    private static List<Map<String, Object>> loggerRows(Purchase purchase) {
        Response response = gateway().queryParam("pan", purchase.pan()).queryParam("stan", purchase.stan())
                .get("/api/transactions/search");
        assertEquals(response.statusCode(), 200, "Logger search: " + response.asString());
        List<Map<String, Object>> transactions = response.jsonPath().getList("transactions");
        return transactions.stream().filter(row -> purchase.stan().equals(row.get("stan"))
                && purchase.terminal().equals(row.get("terminalId"))).toList();
    }

    private static void checkLogger(SoftAssert checks, Purchase purchase, String status, String reason) {
        checkEventually(checks, "Logger transaction " + purchase.stan(), () -> {
            List<Map<String, Object>> rows = await().atMost(LOG_TIMEOUT).pollInterval(Duration.ofMillis(200))
                    .until(() -> loggerRows(purchase), found -> !found.isEmpty());
            Reporter.log("logger pan=" + purchase.pan() + " stan=" + purchase.stan() + " rows=" + rows, true);
            checks.assertEquals(rows.size(), 1, "async: one logger row");
            Map<String, Object> row = rows.getFirst();
            checks.assertEquals(row.get("pan"), purchase.pan(), "async: PAN");
            checks.assertEquals(row.get("status"), status, "async: authorization status");
            checks.assertEquals(row.get("declineReason"), reason, "async: decline reason");
            checks.assertEquals(row.get("rrn"), purchase.rrn(), "async: same RRN as Gateway");
            checks.assertEquals(row.get("authCode"), purchase.body().get("authCode"), "async: same auth code as Gateway");
            checks.assertEquals(new BigDecimal(row.get("amount").toString())
                    .compareTo(BigDecimal.valueOf(purchase.amount())), 0, "async: transaction amount");
        });
    }

    private static void checkNotification(SoftAssert checks, Purchase purchase, String type) {
        checkEventually(checks, type + " for " + purchase.stan(), () -> {
            List<String> events = await().atMost(Duration.ofSeconds(12)).pollInterval(Duration.ofMillis(200))
                    .until(() -> rows("""
                            SELECT concat_ws(':', event_type, payload ->> 'rrn', payload ->> 'amount')
                              FROM card_notifications WHERE payload ->> 'pan' = ? ORDER BY received_at
                            """, purchase.pan()).stream().filter(event -> event.startsWith(type + ":")).toList(),
                            found -> !found.isEmpty());
            Reporter.log("notification pan=" + purchase.pan() + " " + events, true);
            checks.assertEquals(events, List.of(type + ":" + purchase.rrn() + ":" + purchase.amount()),
                    "async: one correlated notification");
        });
    }

    private static void checkEventually(SoftAssert checks, String label, Runnable assertion) {
        try {
            assertion.run();
        } catch (ConditionTimeoutException ex) {
            checks.fail("async: " + label + " timed out", ex);
        }
    }

    private record Purchase(String pan, String stan, String terminal, int amount, Map<String, Object> body) {
        String rrn() {
            return (String) body.get("rrn");
        }
    }
}
