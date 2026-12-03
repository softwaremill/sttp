package sttp.client4.curl.zio

import _root_.zio._
import sttp.client4.Backend
import sttp.client4.impl.zio.RIOMonadAsyncError
import sttp.client4.wrappers.FollowRedirectsBackend

import java.nio.file.Path

class CurlZioBackend private (verbose: Boolean, override protected val caFile: Option[Path])
    extends sttp.client4.curl.AbstractSyncCurlBackend[Task](RIOMonadAsyncError[Any], verbose)
    with Backend[Task]

/** In all factory methods, `caFile` is a PEM file to use as libcurl's CA bundle, instead of the default one. */
object CurlZioBackend {
  def apply(verbose: Boolean = false, caFile: Option[Path] = None): Backend[Task] =
    FollowRedirectsBackend(new CurlZioBackend(verbose, caFile))

  def layer(verbose: Boolean = false, caFile: Option[Path] = None): ZLayer[Any, Throwable, Backend[Task]] =
    ZLayer.scoped(scoped(verbose, caFile))

  def scoped(verbose: Boolean = false, caFile: Option[Path] = None): ZIO[Scope, Throwable, Backend[Task]] =
    ZIO.acquireRelease(ZIO.attempt(apply(verbose, caFile)))(_.close().ignore)

  // binary compatibility
  private[curl] def apply(verbose: Boolean): Backend[Task] = apply(verbose, None)
  private[curl] def layer(verbose: Boolean): ZLayer[Any, Throwable, Backend[Task]] = layer(verbose, None)
  private[curl] def scoped(verbose: Boolean): ZIO[Scope, Throwable, Backend[Task]] = scoped(verbose, None)
}
