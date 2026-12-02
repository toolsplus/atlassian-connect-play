package io.toolsplus.atlassian.connect.play.actions.asymmetric

import cats.implicits._
import io.toolsplus.atlassian.connect.play.actions.{
  ForgeRemoteActionRefiner,
  ForgeRemoteRequest,
  HeaderAuthenticatedActionBuilder
}
import io.toolsplus.atlassian.connect.play.auth.frc.ForgeRemoteContext
import io.toolsplus.atlassian.connect.play.auth.frc.jwt.ForgeRemoteJwtAuthenticationProvider
import io.toolsplus.atlassian.connect.play.auth.jwt.VerificationKeysUnavailableError
import org.apache.pekko.stream.Materializer
import play.api.mvc.Results.{ServiceUnavailable, Unauthorized}
import play.api.mvc.{
  ActionBuilder,
  ActionRefiner,
  AnyContent,
  BodyParsers,
  Request,
  Result,
  WrappedRequest
}

import javax.inject.Inject
import scala.concurrent.{ExecutionContext, Future}

case class ForgeRemoteContextRequest[A](context: ForgeRemoteContext,
                                        request: ForgeRemoteRequest[A])
    extends WrappedRequest[A](request)

case class ForgeRemoteSignedForgeRemoteContextActionRefiner(
    authenticationProvider: ForgeRemoteJwtAuthenticationProvider)(
    implicit val executionContext: ExecutionContext)
    extends ActionRefiner[ForgeRemoteRequest, ForgeRemoteContextRequest] {
  override def refine[A](request: ForgeRemoteRequest[A])
    : Future[Either[Result, ForgeRemoteContextRequest[A]]] = {
    Future.successful(
      authenticationProvider
        .authenticate(request.credentials)
        .map(ForgeRemoteContextRequest(_, request))
        .leftMap {
          case _: VerificationKeysUnavailableError =>
            ServiceUnavailable(
              "Forge Invocation Token verification keys are temporarily unavailable")
          case e => Unauthorized(s"JWT validation failed: ${e.getMessage}")
        })
  }
}

class ForgeRemoteSignedForgeRemoteContextAction @Inject()(
    bodyParser: BodyParsers.Default,
    forgeRemoteActionRefiner: ForgeRemoteActionRefiner,
    authenticationProvider: ForgeRemoteJwtAuthenticationProvider,
    materializer: Materializer)(implicit executionCtx: ExecutionContext) {

  private val refiner = ForgeRemoteSignedForgeRemoteContextActionRefiner(
    authenticationProvider)

  /**
    * Creates an action builder that validates requests signed by Forge Remote Compute.
    *
    * The Forge Invocation Token is validated before the request body is parsed, so requests that
    * fail validation are rejected without reading their body. This only holds if the returned
    * builder is the outermost one, see [[HeaderAuthenticatedActionBuilder]].
    *
    * @return Play action for Forge Remote Compute requests
    */
  def authenticate: ActionBuilder[ForgeRemoteContextRequest, AnyContent] =
    new HeaderAuthenticatedActionBuilder[ForgeRemoteContextRequest](
      bodyParser,
      materializer,
      executionCtx) {
      override protected def authenticate(request: Request[Unit])
        : Future[Either[Result, ForgeRemoteContextRequest[Unit]]] =
        forgeRemoteActionRefiner.refine(request).flatMap {
          case Left(result)              => Future.successful(Left(result))
          case Right(forgeRemoteRequest) => refiner.refine(forgeRemoteRequest)
        }

      override protected def withBody[A](
          authenticated: ForgeRemoteContextRequest[Unit],
          request: Request[A]): ForgeRemoteContextRequest[A] =
        authenticated.copy(
          request = authenticated.request.copy(request = request))
    }
}
