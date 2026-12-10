package io.toolsplus.atlassian.connect.play.actions

import org.apache.pekko.pattern.after
import play.api.Application
import play.api.mvc._

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import scala.concurrent.duration._
import scala.util.Try

case class UserHeaderRequest[A](user: String, request: Request[A])
    extends WrappedRequest[A](request)

/** Authenticates requests that carry an `X-User` header. */
class UserHeaderActionBuilder(
    app: Application,
    delay: FiniteDuration = Duration.Zero,
    failure: Option[Throwable] = None
) extends HeaderAuthenticatedActionBuilder[UserHeaderRequest](
      app.injector.instanceOf[BodyParsers.Default],
      global
    ) {
  val authentications = new AtomicInteger(0)

  override protected def authenticate(
      request: Request[Unit]
  ): Future[Either[Result, UserHeaderRequest[Unit]]] =
    after(delay, app.actorSystem.scheduler) {
      Future.fromTry(Try {
        authentications.incrementAndGet()
        failure.foreach(throw _)
        request.headers
          .get("X-User")
          .map(UserHeaderRequest(_, request))
          .toRight(Results.Unauthorized)
      })
    }

  override protected def withBody[A](
      authenticated: UserHeaderRequest[Unit],
      request: Request[A]
  ): UserHeaderRequest[A] = authenticated.copy(request = request)
}
