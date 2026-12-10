package io.toolsplus.atlassian.connect.play.actions

import io.toolsplus.atlassian.connect.play.TestSpec
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.stream.snapshot.MaterializerState
import org.apache.pekko.util.ByteString
import org.scalatest.concurrent.Eventually
import org.scalatestplus.play.guice.GuiceOneAppPerSuite
import play.api.Application
import play.api.http.Status.{FORBIDDEN, OK, UNAUTHORIZED}
import play.api.inject.guice.GuiceApplicationBuilder
import play.api.mvc._
import play.api.test.FakeRequest
import play.api.test.Helpers.{contentAsString, status}

import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import scala.concurrent.duration._

class HeaderAuthenticatedActionBuilderSpec
    extends TestSpec
    with GuiceOneAppPerSuite
    with Eventually {

  val slowAuthentication: FiniteDuration = 1.second

  override def fakeApplication(): Application =
    GuiceApplicationBuilder()
      .configure(
        "pekko.stream.materializer.subscription-timeout.timeout" -> "200ms"
      )
      .build()

  implicit lazy val materializer: Materializer = app.materializer

  lazy val parse: PlayBodyParsers = app.injector.instanceOf[PlayBodyParsers]

  def echo(
      builder: ActionBuilder[UserHeaderRequest, AnyContent],
      probe: BodyProbe
  ) =
    builder.async(probe.parser) { request =>
      Future.successful(Results.Ok(s"${request.user}:${request.body}"))
    }

  def runningStreams(): Int =
    await(MaterializerState.streamSnapshots(materializer)).size

  def runThroughFilter(
      action: EssentialAction,
      header: RequestHeader,
      body: Source[ByteString, _]
  ): Future[Result] =
    action(header).map(identity).run(body)

  "HeaderAuthenticatedActionBuilder" when {

    "handling a request" should {

      "reject an unauthenticated request without reading its body" in {
        val builder = new UserHeaderActionBuilder(app)
        val probe = new BodyProbe("payload", parse)
        val header: RequestHeader = FakeRequest("POST", "/")

        val result = echo(builder, probe)(header).run(probe.body)

        status(result) mustBe UNAUTHORIZED
        probe.wasParserInvoked mustBe false
        probe.wasBodyRead mustBe false
        builder.authentications.get mustBe 1
      }

      "parse the body of an authenticated request and authenticate once" in {
        val builder = new UserHeaderActionBuilder(app)
        val probe = new BodyProbe("payload", parse)
        val header: RequestHeader =
          FakeRequest("POST", "/").withHeaders("X-User" -> "alice")

        val result = echo(builder, probe)(header).run(probe.body)

        status(result) mustBe OK
        contentAsString(result) mustBe "alice:payload"
        builder.authentications.get mustBe 1
      }

      "reject before parsing when composed with another action function" in {
        val builder = new UserHeaderActionBuilder(app)
        val forbidAll = new ActionFilter[UserHeaderRequest] {
          override protected def executionContext = global
          override protected def filter[A](request: UserHeaderRequest[A]) =
            Future.successful(Some(Results.Forbidden))
        }
        val probe = new BodyProbe("payload", parse)

        val unauthenticated: RequestHeader = FakeRequest("POST", "/")
        val unauthenticatedResult =
          echo(builder.andThen(forbidAll), probe)(unauthenticated)
            .run(probe.body)

        status(unauthenticatedResult) mustBe UNAUTHORIZED
        probe.wasParserInvoked mustBe false
        probe.wasBodyRead mustBe false

        val authenticated: RequestHeader =
          FakeRequest("POST", "/").withHeaders("X-User" -> "alice")
        val authenticatedResult =
          echo(builder.andThen(forbidAll), probe)(authenticated)
            .run(probe.body)

        status(authenticatedResult) mustBe FORBIDDEN
      }
    }

    "authentication takes longer than the stream subscription timeout" should {

      "parse the body of an authenticated request" in {
        val builder =
          new UserHeaderActionBuilder(app, delay = slowAuthentication)
        val probe = new BodyProbe("payload", parse)
        val header: RequestHeader =
          FakeRequest("POST", "/").withHeaders("X-User" -> "alice")

        val result =
          runThroughFilter(echo(builder, probe), header, probe.body)

        status(result) mustBe OK
        contentAsString(result) mustBe "alice:payload"
        builder.authentications.get mustBe 1
      }

      "handle an authenticated request without body" in {
        val builder =
          new UserHeaderActionBuilder(app, delay = slowAuthentication)
        val probe = new BodyProbe("unused", parse)
        val header: RequestHeader =
          FakeRequest("GET", "/").withHeaders("X-User" -> "alice")

        val result =
          runThroughFilter(echo(builder, probe), header, Source.empty)

        status(result) mustBe OK
        contentAsString(result) mustBe "alice:"
      }

      "parse a body that arrives in several chunks" in {
        val builder =
          new UserHeaderActionBuilder(app, delay = slowAuthentication)
        val probe = new BodyProbe("unused", parse)
        val header: RequestHeader =
          FakeRequest("POST", "/").withHeaders("X-User" -> "alice")
        val body = Source(List("pay", "lo", "ad").map(ByteString(_)))

        val result = runThroughFilter(echo(builder, probe), header, body)

        status(result) mustBe OK
        contentAsString(result) mustBe "alice:payload"
      }

      "reject an unauthenticated request without reading its body" in {
        val builder =
          new UserHeaderActionBuilder(app, delay = slowAuthentication)
        val probe = new BodyProbe("payload", parse)
        val header: RequestHeader = FakeRequest("POST", "/")

        val result =
          runThroughFilter(echo(builder, probe), header, probe.body)

        status(result) mustBe UNAUTHORIZED
        probe.wasParserInvoked mustBe false
        probe.wasBodyRead mustBe false
      }

      "fail with the authentication exception without reading the body" in {
        val failure = new IllegalArgumentException("authentication failed")
        val builder = new UserHeaderActionBuilder(
          app,
          delay = slowAuthentication,
          failure = Some(failure)
        )
        val probe = new BodyProbe("payload", parse)
        val header: RequestHeader =
          FakeRequest("POST", "/").withHeaders("X-User" -> "alice")

        val result =
          runThroughFilter(echo(builder, probe), header, probe.body)

        (the[IllegalArgumentException] thrownBy await(result)) mustBe failure
        probe.wasParserInvoked mustBe false
        probe.wasBodyRead mustBe false
      }
    }

    "a request completes" should {

      "not leave a running stream behind" in {
        val builder = new UserHeaderActionBuilder(app)
        val probe = new BodyProbe("payload", parse)
        val authenticated: RequestHeader =
          FakeRequest("POST", "/").withHeaders("X-User" -> "alice")
        val unauthenticated: RequestHeader = FakeRequest("POST", "/")

        status(echo(builder, probe)(authenticated).run(probe.body)) mustBe OK
        status(
          echo(builder, probe)(unauthenticated).run(probe.body)
        ) mustBe UNAUTHORIZED

        eventually(timeout(5.seconds)) {
          runningStreams() mustBe 0
        }
      }
    }

    "invoked with an already parsed request" should {

      "authenticate the request" in {
        val builder = new UserHeaderActionBuilder(app)
        val action = echo(builder, new BodyProbe("unused", parse))

        val authenticated =
          action(FakeRequest().withHeaders("X-User" -> "alice").withBody("hi"))
        status(authenticated) mustBe OK
        contentAsString(authenticated) mustBe "alice:hi"

        status(action(FakeRequest().withBody("hi"))) mustBe UNAUTHORIZED
        builder.authentications.get mustBe 2
      }
    }
  }
}
