package sttp.client4.internal.httpclient

import sttp.capabilities.Streams
import sttp.client4._
import sttp.client4.internal._
import sttp.model.ResponseMetadata
import sttp.monad.MonadError
import sttp.monad.syntax._
import sttp.ws.{WebSocket, WebSocketFrame}

private[client4] trait BodyFromHttpClient[F[_], S, B] {
  val streams: Streams[S]
  implicit def monad: MonadError[F]
  def compileWebSocketPipe(ws: WebSocket[F], pipe: streams.Pipe[WebSocketFrame.Data[?], WebSocketFrame]): F[Unit]

  def apply[T](
      response: Either[B, WebSocket[F]],
      responseAs: ResponseAsDelegate[T, ?],
      responseMetadata: ResponseMetadata,
      cancelBody: () => F[Unit]
  ): F[T] = bodyFromResponseAs(cancelBody)(responseAs, responseMetadata, response)

  /** @param cancelBody
    *   Releases the response body without reading it (closing the connection if needed). Never blocks, and has no
    *   effect if the body is already being consumed.
    */
  protected def bodyFromResponseAs(
      cancelBody: () => F[Unit]
  ): BodyFromResponseAs[F, B, WebSocket[F], streams.BinaryStream] = bodyFromResponseAs

  // binary compatibility: effect modules built against core < 4.1.4 override this instead of the method above
  protected def bodyFromResponseAs: BodyFromResponseAs[F, B, WebSocket[F], streams.BinaryStream] =
    throw new UnsupportedOperationException("bodyFromResponseAs(cancelBody) must be overridden")

  protected def bodyFromWs[T](r: GenericWebSocketResponseAs[T, ?], ws: WebSocket[F], meta: ResponseMetadata): F[T] =
    r match {
      case ResponseAsWebSocket(f) =>
        f.asInstanceOf[(WebSocket[F], ResponseMetadata) => F[T]](ws, meta).ensure(ws.close())
      case ResponseAsWebSocketUnsafe()     => ws.unit.asInstanceOf[F[T]]
      case ResponseAsWebSocketStream(_, p) =>
        compileWebSocketPipe(ws, p.asInstanceOf[streams.Pipe[WebSocketFrame.Data[?], WebSocketFrame]])
    }
}
