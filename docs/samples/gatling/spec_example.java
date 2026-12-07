package simulations;

import static io.gatling.javaapi.core.CoreDsl.*;
import static io.gatling.javaapi.http.HttpDsl.*;

import io.gatling.javaapi.core.*;
import io.gatling.javaapi.http.*;

public class ApiSimulation extends Simulation {

  HttpProtocolBuilder httpProtocol = http.baseUrl("https://api.example.com");

  ScenarioBuilder scn = scenario("Create user")
      .exec(
          http("create user")
              .post("/v1/users")
              .header("Content-Type", "application/json")
              .header("Authorization", "Bearer abc123")
              .body(StringBody("{\"name\":\"John\",\"age\":30}")));

  {
    setUp(scn.injectOpen(atOnceUsers(1))).protocols(httpProtocol);
  }
}
