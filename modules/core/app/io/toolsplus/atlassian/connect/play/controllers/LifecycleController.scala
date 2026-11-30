package io.toolsplus.atlassian.connect.play.controllers

import com.google.inject.Inject
import io.circe.Decoder
import io.circe.generic.auto._
import io.toolsplus.atlassian.connect.play.actions.asymmetric.AsymmetricallySignedAtlassianHostUserAction
import io.toolsplus.atlassian.connect.play.api.models.AppProperties
import io.toolsplus.atlassian.connect.play.auth.jwt.CanonicalHttpRequestQshProvider
import io.toolsplus.atlassian.connect.play.models.{GenericEvent, InstalledEvent}
import io.toolsplus.atlassian.connect.play.services._
import play.api.libs.circe.Circe
import play.api.mvc.{Action, BaseController, BodyParser, ControllerComponents}

import scala.concurrent.ExecutionContext

/** Controller that handles the app install and uninstall lifecycle callbacks.
  */
class LifecycleController @Inject() (
    val controllerComponents: ControllerComponents,
    lifecycleService: LifecycleService,
    asymmetricallySignedAtlassianHostUserAction: AsymmetricallySignedAtlassianHostUserAction,
    appProperties: AppProperties,
    implicit val executionContext: ExecutionContext
) extends BaseController
    with Circe {

  def installed: Action[InstalledEvent] = {
    asymmetricallySignedAtlassianHostUserAction
      .authenticateWith(CanonicalHttpRequestQshProvider)
      .async(lifecycleEvent[InstalledEvent]) { implicit request =>
        lifecycleService.installed(request.body).value map {
          case Right(_) => Ok
          case Left(e)  =>
            e match {
              case MissingAtlassianHostError      => BadRequest
              case InvalidLifecycleEventTypeError => BadRequest
              case HostForbiddenError             => Forbidden
              case MissingJwtError                =>
                Unauthorized.withHeaders(
                  WWW_AUTHENTICATE -> s"""JWT realm="${appProperties.key}""""
                )
            }
        }
      }
  }

  def uninstalled: Action[GenericEvent] =
    asymmetricallySignedAtlassianHostUserAction
      .authenticateWith(CanonicalHttpRequestQshProvider)
      .async(lifecycleEvent[GenericEvent]) { implicit request =>
        lifecycleService.uninstalled(request.body, request.hostUser).value map {
          case Right(_) => NoContent
          case Left(e)  =>
            e match {
              case MissingAtlassianHostError      => NoContent
              case InvalidLifecycleEventTypeError => BadRequest
              case HostForbiddenError             => Forbidden
              case MissingJwtError                =>
                Unauthorized.withHeaders(
                  WWW_AUTHENTICATE -> s"""JWT realm="${appProperties.key}""""
                )
            }
        }
      }

  /** Parses a lifecycle event from a JSON body of at most
    * [[LifecycleController.MaxLifecycleEventLength]] bytes. Larger bodies are
    * rejected with 413 Payload Too Large.
    */
  private def lifecycleEvent[T: Decoder]: BodyParser[T] =
    circe
      .json(LifecycleController.MaxLifecycleEventLength)
      .validate(_.as[T].left.map(onCirceError))

}

object LifecycleController {

  /** Maximum size of a lifecycle event body in bytes.
    *
    * Lifecycle payloads are around 1-2 KB. The limit is independent of
    * `play.http.parser.maxMemoryBuffer`, which apps may raise for other
    * endpoints.
    */
  val MaxLifecycleEventLength: Long = 64 * 1024
}
