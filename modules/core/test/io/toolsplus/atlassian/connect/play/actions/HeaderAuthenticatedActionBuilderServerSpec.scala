package io.toolsplus.atlassian.connect.play.actions

import io.toolsplus.atlassian.connect.play.TestSpec
import org.scalatestplus.play.guice.GuiceOneServerPerSuite
import play.api.Application
import play.api.inject.guice.GuiceApplicationBuilder
import play.api.mvc._

import java.io.{ByteArrayOutputStream, IOException}
import java.net.{Socket, SocketTimeoutException}
import java.nio.charset.StandardCharsets.UTF_8
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import scala.concurrent.duration._

class HeaderAuthenticatedActionBuilderServerSpec
    extends TestSpec
    with GuiceOneServerPerSuite {

  val slowAuthentication: FiniteDuration = 1.second

  override def fakeApplication(): Application =
    GuiceApplicationBuilder()
      .configure(
        "play.filters.disabled" -> Seq("play.filters.csrf.CSRFFilter"),
        "pekko.stream.materializer.subscription-timeout.timeout" -> "200ms"
      )
      .appRoutes { app =>
        val parse = app.injector.instanceOf[PlayBodyParsers]
        def echo(builder: UserHeaderActionBuilder) =
          builder.async(parse.tolerantText) { request =>
            Future.successful(Results.Ok(s"${request.user}:${request.body}"))
          }
        val slow = echo(new UserHeaderActionBuilder(app, slowAuthentication))
        val failing = echo(
          new UserHeaderActionBuilder(
            app,
            slowAuthentication,
            Some(new IllegalStateException("authentication failed"))
          )
        )

        {
          case (_, "/echo")    => slow
          case (_, "/failing") => failing
        }
      }
      .build()

  def request(
      method: String,
      path: String,
      headers: Seq[(String, String)],
      body: Array[Byte] = Array.emptyByteArray,
      sendBody: Boolean = true
  ): String = {
    val socket = new Socket("localhost", port)
    socket.setSoTimeout(10000)
    try {
      val out = socket.getOutputStream
      val contentLength =
        if (body.isEmpty) Seq.empty
        else Seq(s"Content-Length: ${body.length}")
      val head = (Seq(
        s"$method $path HTTP/1.1",
        s"Host: localhost:$port",
        "Connection: close"
      ) ++ contentLength ++ headers.map { case (name, value) =>
        s"$name: $value"
      }).mkString("", "\r\n", "\r\n\r\n")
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

  "A HeaderAuthenticatedActionBuilder on a running server" when {

    "authentication takes longer than the stream subscription timeout" should {

      "parse the body of an authenticated request" in {
        val response = request(
          "POST",
          "/echo",
          Seq("Content-Type" -> "text/plain", "X-User" -> "alice"),
          "payload".getBytes(UTF_8)
        )

        statusLine(response) must include("200")
        response must endWith("alice:payload")
      }

      "handle an authenticated request without body" in {
        val response = request("GET", "/echo", Seq("X-User" -> "alice"))

        statusLine(response) must include("200")
        response must endWith("alice:")
      }

      "not ask an unauthenticated request to send its body" in {
        val response = request(
          "POST",
          "/echo",
          Seq("Content-Type" -> "text/plain", "Expect" -> "100-continue"),
          new Array[Byte](1000),
          sendBody = false
        )

        statusLine(response) must include("401")
        response must not include "100 Continue"
      }

      "answer a failed authentication through the error handler without asking for the body" in {
        val response = request(
          "POST",
          "/failing",
          Seq(
            "Content-Type" -> "text/plain",
            "X-User" -> "alice",
            "Expect" -> "100-continue"
          ),
          new Array[Byte](1000),
          sendBody = false
        )

        statusLine(response) must include("500")
        response must include("authentication failed")
        response must not include "100 Continue"
      }
    }
  }
}
