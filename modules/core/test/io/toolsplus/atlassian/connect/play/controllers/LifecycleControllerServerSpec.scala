package io.toolsplus.atlassian.connect.play.controllers

import io.toolsplus.atlassian.connect.play.TestSpec
import io.toolsplus.atlassian.connect.play.actions.JwtActionRefiner
import io.toolsplus.atlassian.connect.play.actions.asymmetric.AsymmetricallySignedAtlassianHostUserAction
import io.toolsplus.atlassian.connect.play.api.models.Predefined.ClientKey
import io.toolsplus.atlassian.connect.play.api.models.{
  AtlassianHost,
  ForgeInstallation
}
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
  CanonicalPlayHttpRequest,
  JwtAuthenticationError
}
import io.toolsplus.atlassian.connect.play.models.{
  PlayAddonProperties,
  PlayAtlassianConnectProperties
}
import io.toolsplus.atlassian.connect.play.services.LifecycleService
import io.toolsplus.atlassian.jwt.generators.util.JwtTestHelper
import org.scalatestplus.play.guice.GuiceOneServerPerSuite
import play.api.Application
import play.api.inject.guice.GuiceApplicationBuilder
import play.api.mvc.{BodyParsers, ControllerComponents}
import play.api.test.FakeRequest

import java.io.{ByteArrayOutputStream, IOException}
import java.net.{Socket, SocketTimeoutException}
import java.nio.charset.StandardCharsets.UTF_8
import java.security.KeyPair
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future

/** Sends lifecycle requests to a real server, so request bodies go through the
  * server's content decoding before they reach the action.
  */
class LifecycleControllerServerSpec
    extends TestSpec
    with GuiceOneServerPerSuite {

  val keyId: String = "0e50fccb-239d-4991-a5db-dc850ba3f236"
  val keyPair: KeyPair = JwtTestHelper.generateKeyPair()
  val publicKey: RSAPublicKey = keyPair.getPublic.asInstanceOf[RSAPublicKey]

  val keyFetches = new AtomicInteger(0)
  val hostLookups = new AtomicInteger(0)
  val hostSaves = new AtomicInteger(0)

  object StubPublicKeyProvider extends PublicKeyProvider(null, null) {
    override def fetchPublicKey(
        keyId: String
    ): Future[Either[JwtAuthenticationError, String]] = {
      keyFetches.incrementAndGet()
      Future.successful(Right(JwtTestHelper.toPemString(publicKey)))
    }
  }

  object StubHostRepository extends AtlassianHostRepository {
    override def all(): Future[Seq[AtlassianHost]] = Future.successful(Seq.empty)
    override def findByClientKey(
        clientKey: ClientKey
    ): Future[Option[AtlassianHost]] = {
      hostLookups.incrementAndGet()
      Future.successful(None)
    }
    override def findUninstalled(): Future[Seq[AtlassianHost]] =
      Future.successful(Seq.empty)
    override def save(host: AtlassianHost): Future[AtlassianHost] = {
      hostSaves.incrementAndGet()
      Future.successful(host)
    }
    override def delete(clientKey: ClientKey): Future[Int] =
      Future.successful(0)
  }

  object StubForgeInstallationRepository extends ForgeInstallationRepository {
    override def all(): Future[Seq[ForgeInstallation]] =
      Future.successful(Seq.empty)
    override def findByInstallationId(
        installationId: String
    ): Future[Option[ForgeInstallation]] = Future.successful(None)
    override def findByClientKey(
        clientKey: ClientKey
    ): Future[Seq[ForgeInstallation]] = Future.successful(Seq.empty)
    override def deleteByClientKey(clientKey: ClientKey): Future[Int] =
      Future.successful(0)
    override def save(
        installation: ForgeInstallation
    ): Future[ForgeInstallation] = Future.successful(installation)
  }

  override def fakeApplication(): Application =
    GuiceApplicationBuilder()
      .configure("play.filters.disabled" -> Seq("play.filters.csrf.CSRFFilter"))
      .appRoutes { app =>
        val appProperties = new PlayAddonProperties(app.configuration)
        val controller = new LifecycleController(
          app.injector.instanceOf[ControllerComponents],
          new LifecycleService(
            StubHostRepository,
            StubForgeInstallationRepository,
            new PlayAtlassianConnectProperties(app.configuration)
          ),
          new AsymmetricallySignedAtlassianHostUserAction(
            app.injector.instanceOf[BodyParsers.Default],
            new JwtActionRefiner(),
            new AsymmetricJwtAuthenticationProvider(
              appProperties,
              StubPublicKeyProvider,
              StubHostRepository
            ),
            app.materializer
          ),
          appProperties,
          global
        )

        { case ("POST", "/installed") => controller.installed }
      }
      .build()

  lazy val appProperties = new PlayAddonProperties(app.configuration)

  val JsonContentType: (String, String) = "Content-Type" -> "application/json"
  val GzipEncoding: (String, String) = "Content-Encoding" -> "gzip"
  val NotGzip: Array[Byte] = "this is not gzip".getBytes(UTF_8)

  def gzip(content: String): Array[Byte] = {
    val out = new ByteArrayOutputStream()
    val gzip = new GZIPOutputStream(out)
    gzip.write(content.getBytes(UTF_8))
    gzip.close()
    out.toByteArray
  }

  def signedJwt(clientKey: ClientKey): String =
    signedAsymmetricJwtStringGen(
      keyId,
      keyPair.getPrivate,
      Seq(
        "iss" -> clientKey,
        "aud" -> appProperties.baseUrl,
        "qsh" -> CanonicalHttpRequestQshProvider.qsh(
          CanonicalPlayHttpRequest(FakeRequest("POST", "/installed"))
        )
      )
    ).retryUntil(_ => true).sample.get

  def resetCounters(): Unit = {
    keyFetches.set(0)
    hostLookups.set(0)
    hostSaves.set(0)
  }

  /** Sends a raw HTTP/1.1 POST to /installed and returns the raw response. */
  def postInstalled(
      headers: Seq[(String, String)],
      body: Array[Byte],
      sendBody: Boolean = true
  ): String = {
    val socket = new Socket("localhost", port)
    socket.setSoTimeout(10000)
    try {
      val out = socket.getOutputStream
      val head = (Seq(
        "POST /installed HTTP/1.1",
        s"Host: localhost:$port",
        "Connection: close",
        s"Content-Length: ${body.length}"
      ) ++ headers.map { case (name, value) => s"$name: $value" })
        .mkString("", "\r\n", "\r\n\r\n")
      out.write(head.getBytes(UTF_8))
      if (sendBody) out.write(body)
      out.flush()
      val response = new ByteArrayOutputStream()
      try socket.getInputStream.transferTo(response)
      catch { case _: SocketTimeoutException | _: IOException => () }
      new String(response.toByteArray, UTF_8)
    } finally socket.close()
  }

  def statusLine(response: String): String =
    response.linesIterator.nextOption().getOrElse("<no response>")

  "POST /installed on a running server" should {

    "reject a gzip-encoded request without JWT before decoding its body" in {
      // Decoding the invalid gzip body would fail the request with 500
      val response = postInstalled(Seq(JsonContentType, GzipEncoding), NotGzip)

      statusLine(response) must include("401")
    }

    "reject a gzip-encoded request with an invalid JWT before decoding its body" in {
      val response = postInstalled(
        Seq(JsonContentType, GzipEncoding, "Authorization" -> "JWT not.a.jwt"),
        NotGzip
      )

      statusLine(response) must include("401")
    }

    "not ask a request without JWT to send its body" in {
      val response = postInstalled(
        Seq(JsonContentType, "Expect" -> "100-continue"),
        new Array[Byte](1000),
        sendBody = false
      )

      statusLine(response) must include("401")
      response must not include "100 Continue"
    }

    "reject a signed gzip body that decompresses beyond the limit with 413" in {
      resetCounters()
      val padding = "x" * LifecycleController.MaxLifecycleEventLength.toInt
      val response = postInstalled(
        Seq(
          JsonContentType,
          GzipEncoding,
          "Authorization" -> s"JWT ${signedJwt("client-key-1")}"
        ),
        gzip(s"""{"padding":"$padding"}""")
      )

      statusLine(response) must include("413")
      keyFetches.get mustBe 1
      hostLookups.get mustBe 1
    }

    "install a host from a signed, gzip-encoded installed event" in {
      resetCounters()
      val event =
        s"""{"key":"${appProperties.key}","clientKey":"client-key-2","sharedSecret":"${"s" * 64}","serverVersion":"100200","pluginsVersion":"1001.0.0","baseUrl":"https://example.atlassian.net","displayUrl":"https://example.atlassian.net","displayUrlServicedeskHelpCenter":"https://example.atlassian.net","productType":"jira","description":"Atlassian JIRA at https://example.atlassian.net","eventType":"installed"}"""
      val response = postInstalled(
        Seq(
          JsonContentType,
          GzipEncoding,
          "Authorization" -> s"JWT ${signedJwt("client-key-2")}"
        ),
        gzip(event)
      )

      statusLine(response) must include("200")
      keyFetches.get mustBe 1
      hostSaves.get mustBe 1
    }
  }
}
