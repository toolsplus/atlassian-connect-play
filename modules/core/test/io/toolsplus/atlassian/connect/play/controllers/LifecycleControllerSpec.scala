package io.toolsplus.atlassian.connect.play.controllers

import io.toolsplus.atlassian.connect.play.TestSpec
import io.toolsplus.atlassian.connect.play.actions.JwtActionRefiner
import io.toolsplus.atlassian.connect.play.actions.asymmetric.AsymmetricallySignedAtlassianHostUserAction
import io.toolsplus.atlassian.connect.play.api.models.Predefined.ClientKey
import io.toolsplus.atlassian.connect.play.api.repositories.{
  AtlassianHostRepository,
  ForgeInstallationRepository
}
import io.toolsplus.atlassian.connect.play.auth.jwt.asymmetric.{
  AsymmetricJwtAuthenticationProvider,
  PublicKeyProvider
}
import io.toolsplus.atlassian.connect.play.auth.jwt.{
  CanonicalHttpRequestQshProvider,
  CanonicalPlayHttpRequest
}
import io.toolsplus.atlassian.connect.play.models.{
  AtlassianConnectProperties,
  PlayAddonProperties
}
import io.toolsplus.atlassian.connect.play.services.LifecycleService
import io.toolsplus.atlassian.jwt.api.Predef.RawJwt
import io.toolsplus.atlassian.jwt.generators.util.JwtTestHelper
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import org.scalacheck.Shrink
import org.scalatestplus.play.guice.GuiceOneAppPerSuite
import play.api.http.HeaderNames.{AUTHORIZATION, CONTENT_TYPE}
import play.api.http.MimeTypes.JSON
import play.api.http.Status.REQUEST_ENTITY_TOO_LARGE
import play.api.mvc.{BodyParsers, ControllerComponents, RequestHeader}
import play.api.test.FakeRequest
import play.api.test.Helpers.status

import java.security.KeyPair
import java.security.interfaces.RSAPublicKey
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future

class LifecycleControllerSpec extends TestSpec with GuiceOneAppPerSuite {

  val appProperties = new PlayAddonProperties(app.configuration)

  val keyId: String = "0e50fccb-239d-4991-a5db-dc850ba3f236"
  val keyPair: KeyPair = JwtTestHelper.generateKeyPair()
  val publicKey: RSAPublicKey = keyPair.getPublic.asInstanceOf[RSAPublicKey]

  val hostRepository: AtlassianHostRepository = mock[AtlassianHostRepository]
  val publicKeyProvider: PublicKeyProvider = mock[PublicKeyProvider]

  val controller = new LifecycleController(
    app.injector.instanceOf[ControllerComponents],
    new LifecycleService(
      hostRepository,
      mock[ForgeInstallationRepository],
      mock[AtlassianConnectProperties]
    ),
    new AsymmetricallySignedAtlassianHostUserAction(
      app.injector.instanceOf[BodyParsers.Default],
      new JwtActionRefiner(),
      new AsymmetricJwtAuthenticationProvider(
        appProperties,
        publicKeyProvider,
        hostRepository
      ),
      app.materializer
    ),
    appProperties,
    global
  )

  "LifecycleController" when {

    "receiving an authenticated lifecycle event larger than the limit" should {

      implicit val rawJwtNoShrink: Shrink[RawJwt] = Shrink.shrinkAny

      val oversizedEvent = ByteString(
        s"""{"padding":"${"x" * LifecycleController.MaxLifecycleEventLength.toInt}"}"""
      )

      def signedRequest(path: String, jwt: RawJwt) =
        FakeRequest("POST", path).withHeaders(
          AUTHORIZATION -> s"JWT $jwt",
          CONTENT_TYPE -> JSON
        )

      def expectAuthentication(clientKey: ClientKey) = {
        (publicKeyProvider
          .fetchPublicKey(_: String))
          .expects(keyId)
          .returning(
            Future.successful(Right(JwtTestHelper.toPemString(publicKey)))
          )
        (hostRepository
          .findByClientKey(_: ClientKey))
          .expects(clientKey)
          .returning(Future.successful(None))
      }

      def lifecycleJwtGen(path: String, clientKey: ClientKey) =
        signedAsymmetricJwtStringGen(
          keyId,
          keyPair.getPrivate,
          Seq(
            "iss" -> clientKey,
            "aud" -> appProperties.baseUrl,
            "qsh" -> CanonicalHttpRequestQshProvider.qsh(
              CanonicalPlayHttpRequest(FakeRequest("POST", path))
            )
          )
        )

      "reject an installed event with 413" in {
        forAll(atlassianHostGen) { host =>
          forAll(lifecycleJwtGen("/installed", host.clientKey)) { jwt =>
            expectAuthentication(host.clientKey)
            val header: RequestHeader =
              signedRequest("/installed", jwt)

            val result = controller
              .installed(header)
              .run(Source.single(oversizedEvent))(app.materializer)

            status(result) mustBe REQUEST_ENTITY_TOO_LARGE
          }
        }
      }

      "reject an uninstalled event with 413" in {
        forAll(atlassianHostGen) { host =>
          forAll(lifecycleJwtGen("/uninstalled", host.clientKey)) { jwt =>
            expectAuthentication(host.clientKey)
            val header: RequestHeader =
              signedRequest("/uninstalled", jwt)

            val result = controller
              .uninstalled(header)
              .run(Source.single(oversizedEvent))(app.materializer)

            status(result) mustBe REQUEST_ENTITY_TOO_LARGE
          }
        }
      }
    }
  }
}
