package simulations

import io.gatling.javaapi.core.*
import io.gatling.javaapi.core.CoreDsl.*
import io.gatling.javaapi.http.HttpDsl.*

class ApiSimulation : Simulation() {

  private val httpProtocol = http.baseUrl("https://api.example.com")

  private val scn = scenario("Create user")
    .exec(
      http("create user")
        .post("/v1/users")
        .header("Content-Type", "application/json")
        .header("Authorization", "Bearer abc123")
        .body(StringBody("{\"name\":\"John\",\"age\":30}"))
    )

  init {
    setUp(scn.injectOpen(atOnceUsers(1))).protocols(httpProtocol)
  }
}
