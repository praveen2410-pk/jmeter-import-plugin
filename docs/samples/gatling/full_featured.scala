package simulations

import io.gatling.core.Predef._
import io.gatling.http.Predef._
import scala.concurrent.duration._

class ShopSimulation extends Simulation {

  val apiBase = "https://api.shop.io"

  val httpProtocol = http
    .baseUrl("https://www.shop.io")
    .acceptHeader("application/json")
    .userAgentHeader("gatling")
    .basicAuth("svc", "pw")

  val users = csv("users.csv").circular

  val browse = exec(http("Home").get("/"))
    .pause(2)
    .group("catalog") {
      exec(http("List").get("/items")
        .queryParam("page", "1")
        .queryParam("q", "red shoes")
        .check(status.is(200)))
      .exec(http("Detail").get("/items/#{itemId}")
        .check(jsonPath("$.id").saveAs("id")))
    }

  val buy = exec(http("Create order")
      .post(s"$apiBase/orders")
      .headers(Map("Content-Type" -> "application/json", "X-Trace" -> "abc"))
      .body(StringBody("""
        |{
        |  "user": "#{username}",
        |  "items": [1, 2]
        |}
        |""".stripMargin)))
    .pause(500.milliseconds)
    .exec(http("Update").put("/orders/#{orderId}").asJson.body(StringBody("""{"state":"paid"}""")))
    .exec(http("Form").post("/login").formParam("user", "bob").formParam("pw", "x y"))
    .exec(http("Delete").delete("/orders/1"))
    .exec { session => session.set("x", 1) }
    .repeat(2) {
      exec(http("Ping").head("/ping"))
    }
    .doIf("#{admin}") { exec(http("Admin").get("/admin")) }

  val scn = scenario("Shop").feed(users).exec(browse).exec(buy)

  setUp(scn.inject(rampUsers(10).during(30.seconds))).protocols(httpProtocol)
}
