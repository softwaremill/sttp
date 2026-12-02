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
  def apply(verbose: Boolean = false): SyncBackend = FollowRedirectsBackend(new CurlBackend(verbose, None))

  /** Uses the given PEM file as libcurl's CA bundle for this backend. */
  def usingCaFile(caFile: Path, verbose: Boolean = false): SyncBackend =
    FollowRedirectsBackend(new CurlBackend(verbose, Some(caFile)))
}

private class CurlTryBackend(verbose: Boolean, override protected val caFile: Option[Path])
    extends AbstractSyncCurlBackend(TryMonad, verbose)
    with Backend[Try] {}

object CurlTryBackend {
  def apply(verbose: Boolean = false): Backend[Try] = FollowRedirectsBackend(new CurlTryBackend(verbose, None))

  /** Uses the given PEM file as libcurl's CA bundle for this backend. */
  def usingCaFile(caFile: Path, verbose: Boolean = false): Backend[Try] =
    FollowRedirectsBackend(new CurlTryBackend(verbose, Some(caFile)))
}
