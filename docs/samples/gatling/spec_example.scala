package simulations

import io.gatling.core.Predef._
import io.gatling.http.Predef._

class ApiSimulation extends Simulation {

  val httpProtocol = http.baseUrl("https://api.example.com")

  val scn = scenario("Create user")
    .exec(
      http("create user")
        .post("/v1/users")
        .header("Content-Type", "application/json")
        .header("Authorization", "Bearer abc123")
        .body(StringBody("""{"name":"John","age":30}"""))
    )

  setUp(scn.inject(atOnceUsers(1))).protocols(httpProtocol)
}
