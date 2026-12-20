package sttp.client4.curl.cats

import cats.effect.kernel.Sync
import sttp.client4.curl.AbstractSyncCurlBackend
import sttp.client4.impl.cats.CatsMonadError
import sttp.client4.wrappers.FollowRedirectsBackend
import sttp.client4.Backend

import java.nio.file.Path

class CurlCatsBackend[F[_]: Sync] private (verbose: Boolean, override protected val caFile: Option[Path])
    extends AbstractSyncCurlBackend[F](new CatsMonadError[F], verbose)
    with Backend[F]

object CurlCatsBackend {

  /** Create a backend using the cats-effect Sync type class.
    *
    * @param verbose
    *   If true, logs request and response summary to the console.
    * @param caFile
    *   A PEM file to use as libcurl's CA bundle, instead of the default one.
    * @return
    *   A backend that uses the Sync type class for effects.
    */
  def apply[F[_]: Sync](verbose: Boolean = false, caFile: Option[Path] = None): Backend[F] =
    FollowRedirectsBackend(new CurlCatsBackend[F](verbose, caFile))

  // binary compatibility
  private[curl] def apply[F[_]: Sync](verbose: Boolean): Backend[F] = apply[F](verbose, None)
}
