package io.toolsplus.atlassian.connect.play.actions

import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import play.api.mvc.{BodyParser, PlayBodyParsers}

import java.util.concurrent.atomic.AtomicBoolean

/** Records whether an action ran its body parser or read the request body.
  */
class BodyProbe(content: String, parse: PlayBodyParsers) {
  private val parserInvoked = new AtomicBoolean(false)
  private val bodyRead = new AtomicBoolean(false)

  /** Request body that records when it is read. */
  val body: Source[ByteString, _] = Source.lazySingle { () =>
    bodyRead.set(true)
    ByteString(content)
  }

  /** Text body parser that records when it is invoked. */
  val parser: BodyParser[String] = BodyParser("probe") { header =>
    parserInvoked.set(true)
    parse.tolerantText(header)
  }

  def wasParserInvoked: Boolean = parserInvoked.get()

  def wasBodyRead: Boolean = bodyRead.get()
}
