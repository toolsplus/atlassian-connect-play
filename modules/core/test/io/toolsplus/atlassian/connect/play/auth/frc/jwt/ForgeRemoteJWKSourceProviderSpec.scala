package io.toolsplus.atlassian.connect.play.auth.frc.jwt

import com.nimbusds.jose.{JWSAlgorithm, JWSHeader, KeySourceException}
import com.nimbusds.jose.jwk.{JWKMatcher, JWKSelector, JWKSet, RSAKey}
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import io.toolsplus.atlassian.connect.play.TestSpec
import io.toolsplus.atlassian.connect.play.models.AtlassianForgeProperties
import io.toolsplus.atlassian.jwt.generators.util.JwtTestHelper
import org.scalatest.BeforeAndAfterAll
import play.api.Configuration
import play.api.inject.DefaultApplicationLifecycle
import play.api.inject.guice.GuiceApplicationBuilder

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.atomic.AtomicInteger
import scala.util.{Failure, Success, Try}

class ForgeRemoteJWKSourceProviderSpec extends TestSpec with BeforeAndAfterAll {

  private val knownKeyId = "known-key-id"

  private val jwkSetJson: Array[Byte] = new JWKSet(
    new RSAKey.Builder(
      JwtTestHelper.generateKeyPair().getPublic.asInstanceOf[RSAPublicKey]
    ).keyID(knownKeyId).build()
  ).toString.getBytes(StandardCharsets.UTF_8)

  private val stagingFetches = new AtomicInteger(0)
  private val productionFetches = new AtomicInteger(0)
  private val unavailableFetches = new AtomicInteger(0)

  private val server: HttpServer =
    HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)

  private def serveJWKSet(
      counter: AtomicInteger
  )(exchange: HttpExchange): Unit = {
    counter.incrementAndGet()
    exchange.getResponseHeaders.add("Content-Type", "application/json")
    exchange.sendResponseHeaders(200, jwkSetJson.length.toLong)
    exchange.getResponseBody.write(jwkSetJson)
    exchange.close()
  }

  server.createContext("/staging/jwks.json", serveJWKSet(stagingFetches) _)
  server.createContext(
    "/production/jwks.json",
    serveJWKSet(productionFetches) _
  )
  server.createContext(
    "/unavailable/jwks.json",
    (exchange: HttpExchange) => {
      unavailableFetches.incrementAndGet()
      exchange.sendResponseHeaders(503, -1)
      exchange.close()
    }
  )
  server.start()

  override def afterAll(): Unit = {
    server.stop(0)
    super.afterAll()
  }

  private val baseUrl = s"http://127.0.0.1:${server.getAddress.getPort}"

  private def forgeConfig(productionPath: String): Configuration =
    Configuration.from(
      Map(
        "atlassian.forge" -> Map(
          "appId" -> "fake-app-id",
          "remote.jwkSetStagingUrl" -> s"$baseUrl/staging/jwks.json",
          "remote.jwkSetProductionUrl" -> s"$baseUrl$productionPath"
        )
      )
    )

  private def resetFetchCounters(): Unit = {
    stagingFetches.set(0)
    productionFetches.set(0)
    unavailableFetches.set(0)
  }

  /** Runs the test with a new provider and fresh fetch counters, and stops the
    * provider's application lifecycle afterwards.
    */
  private def withProvider(
      productionPath: String = "/production/jwks.json"
  )(test: ForgeRemoteJWKSourceProvider => Any): Unit = {
    resetFetchCounters()
    val lifecycle = new DefaultApplicationLifecycle()
    try
      test(
        new ForgeRemoteJWKSourceProvider(
          new AtlassianForgeProperties(forgeConfig(productionPath)),
          lifecycle
        )
      )
    finally await(lifecycle.stop())
  }

  private def contextFor(apiBaseUrl: String): ForgeInvocationContext =
    ForgeInvocationContext(
      App(
        "fake-installation-id",
        apiBaseUrl,
        "fake-id",
        "fake-app-version",
        Environment("fake-type", "fake-id"),
        Module("fake-type", "fake-key"),
        Installation(
          "fake-installation-id",
          Seq(
            InstallationContext(
              "fake-installation-context-name-1",
              "fake-installation-context-url-1"
            )
          )
        ),
        None
      ),
      None,
      None
    )

  private val productionContext =
    contextFor("https://api.atlassian.com/fake/url")
  private val stagingContext =
    contextFor("https://api.stg.atlassian.com/fake/url")

  private def selectorFor(keyId: String) =
    new JWKSelector(new JWKMatcher.Builder().keyID(keyId).build())

  private def lookUpKey(
      provider: ForgeRemoteJWKSourceProvider,
      context: ForgeInvocationContext,
      keyId: String
  ) = provider.getJWKSource(context).get(selectorFor(keyId), context)

  /** Looks up a key that is not in the JWK set and asserts that no key is
    * found. Nimbus either returns no match or, if a refresh of the JWK set is
    * rate-limited, fails with a KeySourceException. Both reject the token.
    */
  private def lookUpUnknownKey(provider: ForgeRemoteJWKSourceProvider): Unit =
    Try(lookUpKey(provider, productionContext, "unknown-key-id")) match {
      case Success(keys)                  => keys mustBe empty
      case Failure(_: KeySourceException) => ()
      case Failure(e)                     => throw e
    }

  "Given a ForgeRemoteJWKSourceProvider" when {

    "looking up keys" should {

      "fetch keys for a production context from the production JWK set" in withProvider() {
        provider =>
          lookUpKey(provider, productionContext, knownKeyId) must have size 1
          productionFetches.get mustBe 1
          stagingFetches.get mustBe 0
      }

      "fetch keys for a staging context from the staging JWK set" in withProvider() {
        provider =>
          lookUpKey(provider, stagingContext, knownKeyId) must have size 1
          stagingFetches.get mustBe 1
          productionFetches.get mustBe 0
      }

      "fetch the JWK set only once across many lookups of a known key" in withProvider() {
        provider =>
          (1 to 20).foreach { _ =>
            lookUpKey(provider, productionContext, knownKeyId) must have size 1
          }
          productionFetches.get mustBe 1
      }

      "not fetch the JWK set on every lookup of an unknown key" in withProvider() {
        provider =>
          lookUpUnknownKey(provider)
          val fetchesAfterFirstLookup = productionFetches.get

          (1 to 20).foreach(_ => lookUpUnknownKey(provider))
          productionFetches.get mustBe fetchesAfterFirstLookup
      }

      "not retry a failed JWK set fetch" in withProvider(
        productionPath = "/unavailable/jwks.json"
      ) { provider =>
        a[KeySourceException] must be thrownBy lookUpKey(
          provider,
          productionContext,
          knownKeyId
        )
        unavailableFetches.get mustBe 1
      }
    }

    "injected" should {

      "share one JWK set download across separately injected key selectors" in {
        resetFetchCounters()
        val app = new GuiceApplicationBuilder()
          .configure(forgeConfig("/production/jwks.json"))
          .build()
        try {
          val header =
            new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(knownKeyId).build()
          (1 to 2).foreach { _ =>
            app.injector
              .instanceOf[ForgeJWSVerificationKeySelector]
              .selectJWSKeys(header, productionContext) must have size 1
          }
          productionFetches.get mustBe 1
        } finally await(app.stop())
      }
    }
  }
}
