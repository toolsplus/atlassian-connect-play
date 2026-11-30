package io.toolsplus.atlassian.connect.play.actions

import io.toolsplus.atlassian.connect.play.TestSpec
import org.apache.pekko.stream.Materializer
import org.scalatestplus.play.guice.GuiceOneAppPerSuite
import play.api.http.Status.{FORBIDDEN, OK, UNAUTHORIZED}
import play.api.mvc._
import play.api.test.FakeRequest
import play.api.test.Helpers.{contentAsString, status}

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future

class HeaderAuthenticatedActionBuilderSpec
    extends TestSpec
    with GuiceOneAppPerSuite {

  implicit lazy val materializer: Materializer = app.materializer

  lazy val parse: PlayBodyParsers = app.injector.instanceOf[PlayBodyParsers]

  case class UserRequest[A](user: String, request: Request[A])
      extends WrappedRequest[A](request)

  /** Authenticates requests that carry an `X-User` header. */
  class TestActionBuilder
      extends HeaderAuthenticatedActionBuilder[UserRequest](
        app.injector.instanceOf[BodyParsers.Default],
        materializer,
        global
      ) {
    val authentications = new AtomicInteger(0)

    override protected def authenticate(
        request: Request[Unit]
    ): Future[Either[Result, UserRequest[Unit]]] =
      Future.successful {
        authentications.incrementAndGet()
        request.headers
          .get("X-User")
          .map(UserRequest(_, request))
          .toRight(Results.Unauthorized)
      }

    override protected def withBody[A](
        authenticated: UserRequest[Unit],
        request: Request[A]
    ): UserRequest[A] = authenticated.copy(request = request)
  }

  def echo(builder: ActionBuilder[UserRequest, AnyContent], probe: BodyProbe) =
    builder.async(probe.parser) { request =>
      Future.successful(Results.Ok(s"${request.user}:${request.body}"))
    }

  "HeaderAuthenticatedActionBuilder" when {

    "handling a request" should {

      "reject an unauthenticated request without reading its body" in {
        val builder = new TestActionBuilder
        val probe = new BodyProbe("payload", parse)
        val header: RequestHeader = FakeRequest("POST", "/")

        val result = echo(builder, probe)(header).run(probe.body)

        status(result) mustBe UNAUTHORIZED
        probe.wasParserInvoked mustBe false
        probe.wasBodyRead mustBe false
        builder.authentications.get mustBe 1
      }

      "parse the body of an authenticated request and authenticate once" in {
        val builder = new TestActionBuilder
        val probe = new BodyProbe("payload", parse)
        val header: RequestHeader =
          FakeRequest("POST", "/").withHeaders("X-User" -> "alice")

        val result = echo(builder, probe)(header).run(probe.body)

        status(result) mustBe OK
        contentAsString(result) mustBe "alice:payload"
        builder.authentications.get mustBe 1
      }

      "reject before parsing when composed with another action function" in {
        val builder = new TestActionBuilder
        val forbidAll = new ActionFilter[UserRequest] {
          override protected def executionContext = global
          override protected def filter[A](request: UserRequest[A]) =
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

    "invoked with an already parsed request" should {

      "authenticate the request" in {
        val builder = new TestActionBuilder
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
