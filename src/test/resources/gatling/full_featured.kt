package simulations

import io.gatling.javaapi.core.*
import io.gatling.javaapi.core.CoreDsl.*
import io.gatling.javaapi.http.HttpDsl.*
import java.time.Duration

class ShopSimulation : Simulation() {
  private val apiBase = "https://api.shop.io"

  private val httpProtocol = http
    .baseUrl("https://www.shop.io")
    .acceptHeader("application/json")
    .header("X-Env", "qa")

  private val browse = exec(http("Home").get("/"))
    .pause(2)
    .group("catalog").on(
      exec(http("List").get("/items").queryParam("page", "1").check(status().is(200)))
    )

  private val buy = exec(
    http("Create order")
      .post("$apiBase/orders")
      .headers(mapOf("Content-Type" to "application/json"))
      .body(StringBody("""
        {
          "user": "#{username}"
        }
      """.trimIndent()))
  )
  .pause(Duration.ofMillis(250))
  .exec { session -> session.set("x", 1) }
  .exec(http("Patch").patch("/orders/1").body(StringBody("{}")))

  private val scn = scenario("Shop").exec(browse).exec(buy)

  init {
    setUp(scn.injectOpen(atOnceUsers(1))).protocols(httpProtocol)
  }
}
