package sttp.client4.curl

import sttp.client4._
import sttp.client4.wrappers.FollowRedirectsBackend
import sttp.monad.{IdentityMonad, TryMonad}

import java.nio.file.Path
import scala.util.Try

// Curl supports redirects, but it doesn't store the history, so using FollowRedirectsBackend is more convenient

private class CurlBackend(verbose: Boolean, override protected val caFile: Option[Path])
    extends AbstractSyncCurlBackend(IdentityMonad, verbose)
    with SyncBackend {}

object CurlBackend {

  /** @param caFile
    *   A PEM file to use as libcurl's CA bundle, instead of the default one.
    */
  def apply(verbose: Boolean = false, caFile: Option[Path] = None): SyncBackend =
    FollowRedirectsBackend(new CurlBackend(verbose, caFile))

  // binary compatibility
  private[curl] def apply(verbose: Boolean): SyncBackend = apply(verbose, None)
}

private class CurlTryBackend(verbose: Boolean, override protected val caFile: Option[Path])
    extends AbstractSyncCurlBackend(TryMonad, verbose)
    with Backend[Try] {}

object CurlTryBackend {

  /** @param caFile
    *   A PEM file to use as libcurl's CA bundle, instead of the default one.
    */
  def apply(verbose: Boolean = false, caFile: Option[Path] = None): Backend[Try] =
    FollowRedirectsBackend(new CurlTryBackend(verbose, caFile))

  // binary compatibility
  private[curl] def apply(verbose: Boolean): Backend[Try] = apply(verbose, None)
}
