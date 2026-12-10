package io.toolsplus.atlassian.connect.play.actions

import org.apache.pekko.stream.scaladsl.{Flow, Keep, Sink, Source}
import org.apache.pekko.util.ByteString
import play.api.libs.streams.Accumulator
import play.api.libs.typedmap.TypedKey
import play.api.mvc._

import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

/** Action builder that authenticates a request from its header before the body
  * parser reads the request body.
  *
  * Play runs an action's body parser before it calls `invokeBlock`. An action
  * builder that authenticates in `invokeBlock` therefore reads, decodes and
  * parses the body of every request, including requests that fail
  * authentication. This builder authenticates on the request header first and
  * answers unauthenticated requests without reading their body.
  *
  * Authentication runs once per request: the authenticated request is handed
  * from the header phase to `invokeBlock` in a private request attribute. When
  * the header phase did not run, `invokeBlock` authenticates instead, after the
  * body has been parsed. That happens when:
  *   - an action is invoked with an already parsed request, for example
  *     `action(request)` in tests
  *   - this builder is not the outermost builder, as in
  *     `other.andThen(thisBuilder)` or `thisBuilder.compose(other)`, because
  *     Play builds the action from the outermost builder
  *   - the built action is wrapped in another `Action` that parses the body
  *     and then calls `action(request)`, as an action composition wrapper
  *     such as `Logging(action)` does
  *
  * Use this builder as the outermost builder, as in
  * `thisBuilder.andThen(other)`, to authenticate before the body is read. Action
  * functions chained after it still run after the body has been parsed.
  *
  * The request body is held back, unread, until authentication completes,
  * however long that takes.
  *
  * @param parser
  *   Default body parser of this action builder
  * @param executionContext
  *   Execution context of this action builder
  * @tparam R
  *   Type of the authenticated request
  */
abstract class HeaderAuthenticatedActionBuilder[R[_]](
    override val parser: BodyParser[AnyContent],
    override val executionContext: ExecutionContext
)
    extends ActionBuilder[R, AnyContent] {

  /** Authenticates the given request.
    *
    * Implementations must only read the request header (method, URI, query
    * string and headers). The request body is not available yet.
    *
    * @param request
    *   Request without body
    * @return
    *   Authenticated request without body, or the result to answer with if
    *   authentication failed
    */
  protected def authenticate(
      request: Request[Unit]
  ): Future[Either[Result, R[Unit]]]

  /** Attaches the parsed request to an authenticated request.
    *
    * @param authenticated
    *   Authenticated request as returned by [[authenticate]]
    * @param request
    *   Request with parsed body
    * @return
    *   Authenticated request with parsed body
    */
  protected def withBody[A](authenticated: R[Unit], request: Request[A]): R[A]

  private val authenticatedRequestKey: TypedKey[R[Unit]] =
    TypedKey("authenticatedRequest")

  override protected def composeAction[A](action: Action[A]): Action[A] =
    new Action[A] {
      override def parser: BodyParser[A] = action.parser

      override def executionContext: ExecutionContext =
        action.executionContext

      override def apply(request: Request[A]): Future[Result] =
        action(request)

      override def apply(
          header: RequestHeader
      ): Accumulator[ByteString, Result] = {
        implicit val ec: ExecutionContext = executionContext

        val accumulator: Future[Accumulator[ByteString, Result]] =
          authenticate(header.withBody(()))
            .map {
              case Left(result) =>
                Accumulator.done(result)
              case Right(authenticated) =>
                action(header.addAttr(authenticatedRequestKey, authenticated))
            }

        Accumulator(holdBodyUntilAvailable(accumulator))
      }
    }

  /** Holds back the body until the accumulator is available, then runs the
    * body into it.
    */
  private def holdBodyUntilAvailable(
      accumulator: Future[Accumulator[ByteString, Result]]
  )(implicit ec: ExecutionContext): Sink[ByteString, Future[Result]] = {
    def toFlow(ready: Accumulator[ByteString, Result]) =
      Flow.fromSinkAndSourceCoupledMat(
        ready.toSink,
        Source.never[Nothing]
      )(Keep.left)

    val flow = accumulator.map(toFlow).recover { case NonFatal(e) =>
      toFlow(Accumulator.done(Future.failed[Result](e)))
    }
    Flow
      .futureFlow(flow)
      .toMat(Sink.ignore)(Keep.left)
      .mapMaterializedValue(_.flatten)
  }

  override def invokeBlock[A](
      request: Request[A],
      block: R[A] => Future[Result]
  ): Future[Result] =
    request.attrs.get(authenticatedRequestKey) match {
      case Some(authenticated) =>
        block(
          withBody(authenticated, request.removeAttr(authenticatedRequestKey))
        )
      case None =>
        authenticate(request.withBody(())).flatMap {
          case Left(result)         => Future.successful(result)
          case Right(authenticated) => block(withBody(authenticated, request))
        }(executionContext)
    }
}
