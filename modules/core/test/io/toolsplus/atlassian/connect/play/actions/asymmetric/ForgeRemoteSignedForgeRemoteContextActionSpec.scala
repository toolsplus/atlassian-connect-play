package io.toolsplus.atlassian.connect.play.actions.asymmetric

import com.nimbusds.jose.jwk.source.JWKSetUnavailableException
import io.toolsplus.atlassian.connect.play.TestSpec
import io.toolsplus.atlassian.connect.play.actions.{
  BodyProbe,
  ForgeRemoteActionRefiner,
  ForgeRemoteRequest
}
import io.toolsplus.atlassian.connect.play.auth.frc.jwt.{
  App,
  Environment,
  ForgeInvocationContext,
  ForgeInvocationTokenGen,
  ForgeJWSVerificationKeySelector,
  ForgeRemoteJwtAuthenticationProvider,
  Installation,
  InstallationContext,
  Module
}
import io.toolsplus.atlassian.connect.play.auth.frc.{
  ForgeRemoteContext,
  ForgeRemoteCredentials
}
import io.toolsplus.atlassian.connect.play.models.AtlassianForgeProperties
import io.toolsplus.atlassian.jwt.generators.util.JwtTestHelper
import org.scalatest.EitherValues
import org.scalatestplus.play.guice.GuiceOneAppPerSuite
import play.api.Configuration
import play.api.http.Status.{OK, SERVICE_UNAVAILABLE, UNAUTHORIZED}
import play.api.mvc.{BodyParsers, PlayBodyParsers, RequestHeader, Results}
import play.api.test.FakeRequest
import play.api.test.Helpers.{contentAsString, status}

import java.security.interfaces.RSAPublicKey
import java.security.{KeyPair, PrivateKey}
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future

class ForgeRemoteSignedForgeRemoteContextActionSpec
    extends TestSpec
    with GuiceOneAppPerSuite
    with ForgeInvocationTokenGen
    with EitherValues {

  val appId = "fake-app-id"

  val config: Configuration =
    Configuration.from(
      Map(
        "atlassian.forge" -> Map(
          "appId" -> appId,
          "remote.jwkSetStagingUrl" -> "fake-jwk-set-staging-url",
          "remote.jwkSetProductionUrl" -> "fake-jwk-set-production-url"
        )
      )
    )
  val forgeProperties = new AtlassianForgeProperties(config)

  val fakeForgeInvocationContext: ForgeInvocationContext =
    ForgeInvocationContext(
      App(
        "fake-installation-id",
        "fake-api-base-url",
        appId,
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

  val keyId: String = "0e50fccb-239d-4991-a5db-dc850ba3f236"
  val keyPair: KeyPair = JwtTestHelper.generateKeyPair()
  val publicKey: RSAPublicKey = keyPair.getPublic.asInstanceOf[RSAPublicKey]
  val privateKey: PrivateKey = keyPair.getPrivate
  val mockForgeJWSVerificationKeySelector: ForgeJWSVerificationKeySelector =
    mock[ForgeJWSVerificationKeySelector]
  val authenticationProvider =
    new ForgeRemoteJwtAuthenticationProvider(
      forgeProperties,
      mockForgeJWSVerificationKeySelector
    )

  "ForgeRemoteSignedForgeRemoteContextAction" when {

    "refining an Forge Remote signed ForgeRemoteRequest" should {

      val refiner: ForgeRemoteSignedForgeRemoteContextActionRefiner =
        ForgeRemoteSignedForgeRemoteContextActionRefiner(authenticationProvider)

      "successfully refine to ForgeRemoteContextRequest" in {
        forAll(
          forgeInvocationTokenGen(fakeForgeInvocationContext, keyId, privateKey)
        ) { invocationToken =>
          (mockForgeJWSVerificationKeySelector.selectJWSKeys _)
            .expects(*, fakeForgeInvocationContext)
            .returning(java.util.List.of(publicKey))

          val forgeRemoteCredentials = ForgeRemoteCredentials(
            "fake-trace-id",
            "fake-span-id",
            invocationToken,
            None,
            None
          )

          val forgeRemoteRequest =
            ForgeRemoteRequest(forgeRemoteCredentials, FakeRequest())

          val result = await {
            refiner.refine(forgeRemoteRequest)
          }
          result mustBe Right(
            ForgeRemoteContextRequest(
              ForgeRemoteContext(
                fakeForgeInvocationContext,
                forgeRemoteCredentials.traceId,
                forgeRemoteCredentials.spanId,
              ),
              forgeRemoteRequest
            )
          )
        }
      }

      "fail to refine if authentication fails" in {
        val anotherKeyPair = JwtTestHelper.generateKeyPair()
        forAll(
          forgeInvocationTokenGen(
            fakeForgeInvocationContext,
            keyId,
            anotherKeyPair.getPrivate
          )
        ) { invocationToken =>
          (mockForgeJWSVerificationKeySelector.selectJWSKeys _)
            .expects(*, fakeForgeInvocationContext)
            .returning(java.util.List.of(publicKey))

          val forgeRemoteCredentials = ForgeRemoteCredentials(
            "fake-trace-id",
            "fake-span-id",
            invocationToken,
            None,
            None
          )

          val forgeRemoteRequest =
            ForgeRemoteRequest(forgeRemoteCredentials, FakeRequest())

          val result = refiner.refine(forgeRemoteRequest)

          status(result.map(_.left.value)) mustBe UNAUTHORIZED
          contentAsString(
            result.map(_.left.value)
          ) startsWith "JWT validation failed"
        }
      }
    }
  }

  "ForgeRemoteSignedForgeRemoteContextAction" when {

    "handling a request" should {

      val action = new ForgeRemoteSignedForgeRemoteContextAction(
        app.injector.instanceOf[BodyParsers.Default],
        new ForgeRemoteActionRefiner(),
        authenticationProvider,
        app.materializer
      )

      "reject a request without Forge Remote credentials without reading its body" in {
        val probe =
          new BodyProbe("payload", app.injector.instanceOf[PlayBodyParsers])
        val header: RequestHeader = FakeRequest("POST", "/forge/remote")

        val result = action
          .authenticate(probe.parser) { _ =>
            Results.Ok
          }(header)
          .run(probe.body)(app.materializer)

        status(result) mustBe UNAUTHORIZED
        probe.wasParserInvoked mustBe false
        probe.wasBodyRead mustBe false
      }

      def forgeRemoteRequest(invocationToken: String): RequestHeader =
        FakeRequest("POST", "/forge/remote").withHeaders(
          "Authorization" -> s"Bearer $invocationToken",
          "x-b3-traceid" -> "fake-trace-id",
          "x-b3-spanid" -> "fake-span-id"
        )

      "reject a request with an invalid Forge Invocation Token without reading its body" in {
        val anotherKeyPair = JwtTestHelper.generateKeyPair()
        forAll(
          forgeInvocationTokenGen(
            fakeForgeInvocationContext,
            keyId,
            anotherKeyPair.getPrivate
          )
        ) { invocationToken =>
          (mockForgeJWSVerificationKeySelector.selectJWSKeys _)
            .expects(*, fakeForgeInvocationContext)
            .returning(java.util.List.of(publicKey))

          val probe =
            new BodyProbe("payload", app.injector.instanceOf[PlayBodyParsers])

          val result = action
            .authenticate(probe.parser) { _ =>
              Results.Ok
            }(forgeRemoteRequest(invocationToken))
            .run(probe.body)(app.materializer)

          status(result) mustBe UNAUTHORIZED
          probe.wasParserInvoked mustBe false
          probe.wasBodyRead mustBe false
        }
      }

      "respond with 503 without reading its body if the verification keys are unavailable" in {
        forAll(
          forgeInvocationTokenGen(fakeForgeInvocationContext, keyId, privateKey)
        ) { invocationToken =>
          (mockForgeJWSVerificationKeySelector.selectJWSKeys _)
            .expects(*, fakeForgeInvocationContext)
            .throwing(new JWKSetUnavailableException("JWK set server unavailable"))

          val probe =
            new BodyProbe("payload", app.injector.instanceOf[PlayBodyParsers])

          val result = action
            .authenticate(probe.parser) { _ =>
              Results.Ok
            }(forgeRemoteRequest(invocationToken))
            .run(probe.body)(app.materializer)

          status(result) mustBe SERVICE_UNAVAILABLE
          probe.wasParserInvoked mustBe false
          probe.wasBodyRead mustBe false
        }
      }

      "authenticate a request once and pass its parsed body to the action" in {
        forAll(
          forgeInvocationTokenGen(fakeForgeInvocationContext, keyId, privateKey)
        ) { invocationToken =>
          (mockForgeJWSVerificationKeySelector.selectJWSKeys _)
            .expects(*, fakeForgeInvocationContext)
            .returning(java.util.List.of(publicKey))
            .once()

          val probe =
            new BodyProbe("payload", app.injector.instanceOf[PlayBodyParsers])

          val result = action
            .authenticate
            .async(probe.parser) { request =>
              Future.successful(
                Results.Ok(
                  s"${request.context.invocationContext.app.installationId}:${request.body}"
                )
              )
            }(forgeRemoteRequest(invocationToken))
            .run(probe.body)(app.materializer)

          status(result) mustBe OK
          contentAsString(result) mustBe "fake-installation-id:payload"
        }
      }
    }
  }
}
