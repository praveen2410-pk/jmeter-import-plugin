package simulations;

import static io.gatling.javaapi.core.CoreDsl.*;
import static io.gatling.javaapi.http.HttpDsl.*;

import io.gatling.javaapi.core.*;
import io.gatling.javaapi.http.*;
import java.time.Duration;
import java.util.Map;

public class ShopSimulation extends Simulation {

  private static final String API = "https://api.shop.io";

  HttpProtocolBuilder httpProtocol = http
      .baseUrl("https://www.shop.io")
      .acceptHeader("application/json")
      .userAgentHeader("gatling")
      .basicAuth("svc", "pw");

  FeederBuilder<String> users = csv("users.csv").circular();

  ChainBuilder browse =
      exec(http("Home").get("/"))
      .pause(2)
      .group("catalog").on(
          exec(http("List").get("/items")
              .queryParam("page", "1")
              .queryParam("q", "red shoes")
              .check(status().is(200)))
          .exec(http("Detail").get("/items/#{itemId}")
              .check(jsonPath("$.id").saveAs("id"))));

  ChainBuilder buy =
      exec(http("Create order")
          .post(API + "/orders")
          .headers(Map.of("Content-Type", "application/json", "X-Trace", "abc"))
          .body(StringBody("""
              {
                "user": "#{username}",
                "items": [1, 2]
              }
              """)))
      .pause(Duration.ofMillis(500))
      .exec(http("Update").put("/orders/#{orderId}").asJson().body(StringBody("{\"state\":\"paid\"}")))
      .exec(http("Form").post("/login").formParam("user", "bob").formParam("pw", "x y"))
      .exec(http("Delete").delete("/orders/1"))
      .exec(http("Patch").patch("/orders/1").body(StringBody("{}")))
      .exec(session -> session.set("x", 1))
      .repeat(2).on(exec(http("Ping").head("/ping")));

  ScenarioBuilder scn = scenario("Shop").feed(users).exec(browse).exec(buy);

  {
    setUp(scn.injectOpen(rampUsers(10).during(30))).protocols(httpProtocol);
  }
}
