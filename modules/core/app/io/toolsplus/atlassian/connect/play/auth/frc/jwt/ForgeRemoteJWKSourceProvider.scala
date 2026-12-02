package io.toolsplus.atlassian.connect.play.auth.frc.jwt

import com.nimbusds.jose.jwk.source.{JWKSource, JWKSourceBuilder}
import com.nimbusds.jose.util.DefaultResourceRetriever
import io.toolsplus.atlassian.connect.play.models.AtlassianForgeProperties
import play.api.inject.ApplicationLifecycle

import java.io.Closeable
import java.net.URI
import javax.inject.{Inject, Singleton}
import scala.concurrent.Future

/** Provides the JWK sources used to verify Forge Invocation Tokens.
  *
  * Each JWK source caches the remote JWK set and rate-limits refreshes, so one
  * instance per JWK set URL must live for the lifetime of the app. Creating a
  * source per request would download the JWK set on every request.
  *
  * The cached JWK set is refreshed on a background thread before it expires, so
  * requests do not wait for the download. Failed downloads are not retried,
  * which shortens the time a slow or unavailable JWK set server can hold up
  * request threads. The sources are closed when the app stops, which shuts down
  * their background refresh threads.
  */
@Singleton
class ForgeRemoteJWKSourceProvider @Inject() (
    forgeProperties: AtlassianForgeProperties,
    lifecycle: ApplicationLifecycle
) {

  // Created on first use rather than in the constructor, so that constructing
  // this class (for example as a mock) has no side effects.
  private lazy val stagingJWKSource =
    createClosedOnStopJWKSource(forgeProperties.forgeRemoteJWKSetStagingUrl)

  private lazy val productionJWKSource =
    createClosedOnStopJWKSource(forgeProperties.forgeRemoteJWKSetProductionUrl)

  private def createClosedOnStopJWKSource(
      jwkSetUrl: String
  ): JWKSource[ForgeInvocationContext] = {
    val source = ForgeRemoteJWKSourceProvider.createJWKSource(jwkSetUrl)
    source match {
      case closeable: Closeable =>
        lifecycle.addStopHook(() => Future.successful(closeable.close()))
      case _ => ()
    }
    source
  }

  /** Selects the JWK source based on the API base URL declared in the Forge
    * invocation context.
    *
    * @param context
    *   Forge invocation context associated with the request
    * @return
    *   JWK source based on the given context
    */
  def getJWKSource(
      context: ForgeInvocationContext
  ): JWKSource[ForgeInvocationContext] =
    if (context.app.apiBaseUrl.startsWith("https://api.stg.atlassian.com/"))
      stagingJWKSource
    else productionJWKSource

}

object ForgeRemoteJWKSourceProvider {
  private val remoteJWKSetHttpConnectTimeoutMs: Int = 1000
  private val remoteJWKSetHttpReadTimeoutMs: Int = 1000
  // Setting the value to zero means infinite
  private val remoteJWKSetHttpEntitySizeLimitByte: Int = 0

  private def createJWKSource(
      jwkSetUrl: String
  ): JWKSource[ForgeInvocationContext] =
    JWKSourceBuilder
      .create[ForgeInvocationContext](
        new URI(jwkSetUrl).toURL,
        new DefaultResourceRetriever(
          remoteJWKSetHttpConnectTimeoutMs,
          remoteJWKSetHttpReadTimeoutMs,
          remoteJWKSetHttpEntitySizeLimitByte
        )
      )
      .refreshAheadCache(JWKSourceBuilder.DEFAULT_REFRESH_AHEAD_TIME, true)
      .build()
}
