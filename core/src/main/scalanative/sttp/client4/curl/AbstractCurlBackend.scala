package sttp.client4.curl

import sttp.capabilities.Effect
import sttp.client4.curl.internal.CurlApi._
import sttp.client4.curl.internal.CurlCode.CurlCode
import sttp.client4.curl.internal.CurlInfo._
import sttp.client4.curl.internal.CurlMCode
import sttp.client4.curl.internal.CurlOption.{Header => _, _}
import sttp.client4.curl.internal._
import sttp.client4.internal._
import sttp.client4._
import sttp.client4.ws.{GotAWebSocketException, NotAWebSocketException}
import sttp.model._
import sttp.monad.MonadError
import sttp.monad.syntax._

import java.io.{ByteArrayInputStream, IOException, InputStream, UnsupportedEncodingException}
import java.net.{ConnectException, MalformedURLException, SocketTimeoutException, UnknownHostException}
import java.nio.file.{Files, Path}

import scala.collection.immutable.Seq
import scala.collection.mutable.ArrayBuffer
import scala.scalanative.libc.stdio.{fclose, fopen, FILE}
import scala.scalanative.libc.stdlib._
import scala.scalanative.libc.string.memcpy
import scala.scalanative.unsafe.{Ptr, _}
import scala.scalanative.unsigned._
import scala.util.{Failure, Success, Try}

abstract class AbstractCurlBackend[F[_]](_monad: MonadError[F], verbose: Boolean) extends GenericBackend[F, Any] {
  override implicit def monad: MonadError[F] = _monad

  protected def caFile: Option[Path] = None

  private def configureCaFile(curl: CurlHandle, path: Path)(implicit z: Zone): CurlCode =
    curl.option(CaInfo, path.toString) match {
      case CurlCode.Ok =>
        // Clear the compiled-in CA directory to avoid adding its trust anchors alongside the bundle.
        // NOT_BUILT_IN means the TLS backend has no CA directory to clear.
        curl.option(Capath, null: Ptr[Byte]) match {
          case CurlCode.NotBuiltIn => CurlCode.Ok
          case other               => other
        }
      case error => error
    }

  /** Given a [[CurlHandle]], perform the request and return a [[CurlCode]]. */
  protected def performCurl(c: CurlHandle): F[CurlCode]

  /** Same as [[performCurl]], but also fails with an exception on bad [[CurlCode]]s. */
  private final def perform(c: CurlHandle, spaces: CurlSpaces): F[CurlCode] = performCurl(c).flatMap[CurlCode] {
    case CurlCode.Ok => monad.unit(CurlCode.Ok)
    case code        => monad.error(AbstractCurlBackend.transferException(code.id, spaces.errorBuffer))
  }

  type R = Any & Effect[F]

  override def close(): F[Unit] = monad.unit(())

  /** A request-specific context, with allocated zones and headers. */
  private class Context() {
    implicit val zone: Zone = Zone.open()
    private val headers = ArrayBuffer[CurlList]()

    /** Create a new Headers list that gets cleaned up when the context is destroyed. */
    def transformHeaders(reqHeaders: Iterable[Header]): CurlList = {
      val h = reqHeaders
        .map(header => s"${header.name}: ${header.value}")
        .foldLeft(new CurlList(null)) { case (acc, h) =>
          new CurlList(acc.ptr.append(h))
        }
      headers += h
      h
    }

    /** Detach headers from this context, transferring cleanup responsibility to the caller.
      *
      * After this call, close() will no longer free the returned headers — the caller must do so. Used in the streaming
      * path to transfer header slist ownership to CurlMultiInputStream, ensuring headers outlive the transfer as
      * required by libcurl's CURLOPT_HTTPHEADER contract.
      */
    def detachHeaders(): Seq[CurlList] = {
      val h = headers.toList
      headers.clear()
      h
    }

    def close() = {
      zone.close()
      headers.foreach(l => if (l.ptr != null) l.ptr.free())
    }
  }

  private object Context {

    /** Create a new context and evaluates the body with it. Closes the context at the end.
      *
      * Note: the .ensure() extension method (from sttp.monad.syntax) calls ensure2, which takes f by-name. This means
      * the try/finally in IdentityMonad.ensure2 properly wraps body(ctx), so ctx.close() runs even on exception.
      */
    def evaluateUsing[T](body: Context => F[T]): F[T] = {
      implicit val ctx = new Context()
      body(ctx).ensure(monad.eval(ctx.close()))
    }
  }

  /* Each request uses a new curl easy handle. Depending on the response description, the transfer is run by one of:
   *   - handleFile: when the body is saved to a file; curl writes it directly to the file
   *   - handleBase: in all other cases, except InputStream responses; the body is read into memory
   *   - handleBaseWithMulti: when the response might be an InputStream; uses curl's multi interface (driveUntilHeaders),
   *     to read the response metadata before the body; an InputStream response is then streamed by
   *     CurlMultiInputStream, while any other response is read into memory (driveToCompletion)
   *
   * handleFile and handleBase run the whole transfer with perform -> performCurl. In AbstractSyncCurlBackend, this
   * drives the transfer using the multi interface on the calling thread (performInterruptibly).
   *
   * All loops using the multi interface wait for at most InterruptCheckIntervalMs at a time, checking if the thread is
   * interrupted in between, so that a request can be cancelled by interrupting the thread.
   */
  override def send[T](request: GenericRequest[T, R]): F[Response[T]] =
    adjustExceptions(request) {

      /** Sets the options common to all handlers, and allocates the response spaces. Returns the failed code if the CA
        * file can't be configured.
        */
      def setUpRequest(curl: CurlHandle)(implicit ctx: Context): Either[CurlCode, CurlSpaces] = {
        implicit val z = ctx.zone
        if (verbose) {
          val _ = curl.option(Verbose, parameter = true)
        }
        caFile.fold[CurlCode](CurlCode.Ok)(path => configureCaFile(curl, path)) match {
          case CurlCode.Ok => Right(setUpHeadersAndSpaces(curl))
          case code        => Left(code)
        }
      }

      def setUpHeadersAndSpaces(curl: CurlHandle)(implicit ctx: Context): CurlSpaces = {
        implicit val z = ctx.zone
        val reqHeaders = collection.mutable.ListBuffer[Header](request.headers*)

        request.body match {
          case _: MultipartBody[_] =>
            reqHeaders += Header.contentType(MediaType.MultipartFormData)
          case _ =>
        }

        val userAgent =
          reqHeaders.find(_.is(HeaderNames.UserAgent)) match {
            case Some(h) => h.value
            case None    => curlUserAgent
          }

        curl.option(
          UserAgent,
          userAgent
        )

        if (reqHeaders.nonEmpty) {
          reqHeaders.find(_.name == "Accept-Encoding").foreach(h => curl.option(AcceptEncoding, h.value))

          val curlHeaders = ctx.transformHeaders(reqHeaders)

          curl.option(HttpHeader, curlHeaders.ptr)
        }

        val spaces = responseSpace
        try curl.option(ErrorBuffer, spaces.errorBuffer)
        catch {
          case e: Throwable =>
            freeSpaces(spaces)
            throw e
        }
        spaces
      }

      /** The chosen handler takes ownership of `curl` and `spaces`, and cleans them up. */
      def sendRequest(curl: CurlHandle, spaces: CurlSpaces)(implicit ctx: Context): F[Response[T]] =
        FileHelpers.getFilePath(request.response.delegate) match {
          case Some(file) => handleFile(request, curl, file, spaces)
          case None if InputStreamResponseDetector.containsInputStreamResponse(request.response.delegate) =>
            handleBaseWithMulti(request, curl, spaces)
          case None => handleBase(request, curl, spaces)
        }

      // F may be evaluated many times (e.g. retries); each evaluation needs its own zone
      monad.suspend {
        Context.evaluateUsing { implicit ctx =>
          val curl = CurlApi.init
          Try(setUpRequest(curl)) match {
            case Success(Right(spaces)) => sendRequest(curl, spaces)
            case Success(Left(code))    =>
              curl.cleanup()
              monad.error(AbstractCurlBackend.transferException(code.id, null))
            case Failure(e) =>
              curl.cleanup()
              monad.error(e)
          }
        }
      }
    }

  private def adjustExceptions[T](request: GenericRequest[?, ?])(t: => F[T]): F[T] =
    SttpClientException.adjustExceptions(monad)(t)(
      SttpClientException.defaultExceptionToSttpClientException(request, _)
    )

  private def handleBase[T](request: GenericRequest[T, R], curl: CurlHandle, spaces: CurlSpaces)(implicit
      ctx: Context
  ) = {
    implicit val z = ctx.zone
    val response = monad
      .suspend {
        setBufferOptions(request, curl, spaces)
        setRequestBody(curl, request.body, request.method)
      }
      .flatMap(_ => perform(curl, spaces))
      .map { _ =>
        curl.info(ResponseCode, spaces.httpCode)
        val responseBody = fetchedBytes(spaces.bodyResp)
        val (statusText, responseHeaders) = parseHeadersAndStatus(fromCString((!spaces.headersResp)._1))
        (StatusCode((!spaces.httpCode).toInt), statusText, responseHeaders, responseBody)
      }
      .ensure(monad.eval { curl.cleanup(); freeSpaces(spaces) })
    monad.flatMap(response) { case (httpCode, statusText, responseHeaders, responseBody) =>
      val responseMetadata = ResponseMetadata(httpCode, statusText, responseHeaders)

      // the response is read into memory
      request.options.onBodyReceived(responseMetadata)

      val body: F[T] = bodyFromResponseAs(request.response, responseMetadata, Left(responseBody))
      monad.map(body) { b =>
        Response[T](
          body = b,
          code = httpCode,
          statusText = statusText,
          headers = responseHeaders,
          history = Nil,
          request = request.onlyMetadata
        )
      }
    }
  }

  private def handleFile[T](request: GenericRequest[T, R], curl: CurlHandle, file: SttpFile, spaces: CurlSpaces)(
      implicit ctx: Context
  ): F[Response[T]] = {
    implicit val z = ctx.zone
    val outputPath = file.toPath.toString
    val outputFilePtr: Ptr[FILE] = fopen(toCString(outputPath), toCString("wb"))
    if (outputFilePtr == null) {
      curl.cleanup()
      freeSpaces(spaces)
      return monad.error(new IOException(s"Cannot open file for writing: $outputPath"))
    }
    val response = monad
      .suspend {
        curl.option(WriteData, outputFilePtr)
        curl.option(Url, request.uri.toString)
        setMethod(curl, request.method)
        setRequestBody(curl, request.body, request.method)
      }
      .flatMap(_ => perform(curl, spaces))
      .map { _ =>
        curl.info(ResponseCode, spaces.httpCode)
        StatusCode((!spaces.httpCode).toInt)
      }
      .ensure(monad.eval { fclose(outputFilePtr); curl.cleanup(); freeSpaces(spaces) })
    monad.flatMap(response) { httpCode =>
      val responseMetadata = ResponseMetadata(httpCode, "", List.empty)
      val body: F[T] = bodyFromResponseAs(request.response, responseMetadata, Left(Array.emptyByteArray))
      monad.map(body) { b =>
        Response[T](
          body = b,
          code = httpCode,
          statusText = "",
          headers = List(Header.contentLength(file.size)),
          history = Nil,
          request = request.onlyMetadata
        )
      }
    }
  }

  private object InputStreamResponseDetector {

    /** Recursively checks if a response descriptor contains any InputStream response types. This inspects through
      * MappedResponseAs, ResponseAsFromMetadata conditions, and ResponseAsBoth. Returns true if ANY branch might
      * produce an InputStream response.
      */
    def containsInputStreamResponse(delegate: GenericResponseAs[?, ?]): Boolean =
      delegate match {
        case ResponseAsInputStream(_) | ResponseAsInputStreamUnsafe => true
        case MappedResponseAs(raw, _, _)                            => containsInputStreamResponse(raw)
        case rfm: ResponseAsFromMetadata[_, _]                      =>
          containsInputStreamResponse(rfm.default) ||
          rfm.conditions.exists(c => containsInputStreamResponse(c.responseAs))
        case ResponseAsBoth(l, r) =>
          containsInputStreamResponse(l) || containsInputStreamResponse(r)
        case _ => false
      }
  }

  private def handleBaseWithMulti[T](request: GenericRequest[T, R], curl: CurlHandle, spaces: CurlSpaces)(implicit
      ctx: Context
  ): F[Response[T]] = {
    implicit val z = ctx.zone
    monad
      .suspend {
        setBufferOptions(request, curl, spaces)
        setRequestBody(curl, request.body, request.method)
      }
      .handleError { case e =>
        curl.cleanup()
        freeSpaces(spaces)
        monad.error(e)
      }
      .flatMap { _ =>
        val multi = CurlApi.multiInit
        multi.addHandle(curl) match {
          case CurlMCode.Ok => transferWithMulti(request, multi, curl, spaces)
          case code         =>
            multi.cleanup()
            curl.cleanup()
            freeSpaces(spaces)
            monad.error(new RuntimeException(s"curl_multi operation failed: $code"))
        }
      }
  }

  /** Runs the transfer of `curl`, already added to `multi`. Takes ownership of `multi`, `curl` and `spaces`. */
  private def transferWithMulti[T](
      request: GenericRequest[T, R],
      multi: CurlMultiHandle,
      curl: CurlHandle,
      spaces: CurlSpaces
  )(implicit ctx: Context): F[Response[T]] = {
    implicit val z = ctx.zone
    // Track whether native resources (multi, curl, spaces) have already been cleaned up —
    // either by transferring ownership to CurlMultiInputStream or by explicit freeing in a fallback path.
    // When true, the outer catch block must NOT attempt to free them (would double-free).
    var resourcesCleaned = false
    try {
      // Phase 1: Drive until headers are received
      driveUntilHeaders(multi, curl)

      // Read response metadata
      curl.info(ResponseCode, spaces.httpCode)
      val httpCode = StatusCode((!spaces.httpCode).toInt)

      // Check for transfer-level failure (connection refused, DNS error, etc.).
      // curl_multi_perform returns CURLM_OK even when individual transfers fail;
      // the failure is only visible via httpCode==0 and curl_multi_info_read.
      if (httpCode == StatusCode(0)) {
        val transferResult = multi.infoReadResult(null)
        if (transferResult > 0) throw AbstractCurlBackend.transferException(transferResult, spaces.errorBuffer)
        else throw new RuntimeException(s"Request to ${request.uri} failed: no HTTP response received")
      }

      val (statusText, responseHeaders) = parseHeadersAndStatus(fromCString((!spaces.headersResp)._1))
      val responseMetadata = ResponseMetadata(httpCode, statusText, responseHeaders)
      request.options.onBodyReceived(responseMetadata)

      // Phase 2: Resolve actual response type and dispatch
      val resolvedAs = resolveResponseAs(request.response.delegate, responseMetadata)

      if (isDirectInputStreamResponse(resolvedAs)) {
        // TRUE STREAMING PATH
        // Transfer ownership of handles+buffers AND header slists to the InputStream.
        // Detach headers from Context so they survive past Context.close() — libcurl's
        // CURLOPT_HTTPHEADER contract requires the slist to outlive the transfer.
        val detachedHeaders = ctx.detachHeaders()
        val inputStream = new CurlMultiInputStream(
          multi,
          curl,
          spaces.bodyResp,
          spaces.headersResp,
          spaces.httpCode,
          spaces.errorBuffer,
          detachedHeaders
        )
        resourcesCleaned = true
        try {
          val body: F[T] = dispatchInputStreamResponse(
            request.response.delegate,
            inputStream,
            responseMetadata
          )
          monad.map(body) { b =>
            Response[T](
              body = b,
              code = httpCode,
              statusText = statusText,
              headers = responseHeaders,
              history = Nil,
              request = request.onlyMetadata
            )
          }
        } catch {
          case e: Throwable =>
            inputStream.close() // frees multi, curl, spaces, AND headers
            throw e
        }
      } else {
        // NON-STREAMING FALLBACK (e.g., error branch of asEither)
        // Drain remaining body, then handle normally
        driveToCompletion(multi)
        val transferResult = multi.infoReadResult(null)
        if (transferResult > 0) throw AbstractCurlBackend.transferException(transferResult, spaces.errorBuffer)

        val responseBody = fetchedBytes(spaces.bodyResp)
        // Clean up multi resources
        val _ = multi.removeHandle(curl)
        multi.cleanup()
        curl.cleanup()
        freeSpaces(spaces)
        resourcesCleaned = true // prevent double-free in outer catch

        val body: F[T] = bodyFromResponseAs(request.response, responseMetadata, Left(responseBody))
        monad.map(body) { b =>
          Response[T](
            body = b,
            code = httpCode,
            statusText = statusText,
            headers = responseHeaders,
            history = Nil,
            request = request.onlyMetadata
          )
        }
      }
    } catch {
      // raised as F errors: ZIO treats exceptions thrown inside flatMap as defects, which skip error handling
      case e: Throwable if !resourcesCleaned =>
        // Clean up multi + curl + spaces on failure before ownership was transferred
        val _ = multi.removeHandle(curl)
        multi.cleanup()
        curl.cleanup()
        freeSpaces(spaces)
        monad.error(e)
      case e: Throwable => monad.error(e)
    }
  }

  /** Drives the curl_multi transfer until response headers are available (HTTP status code > 0) or the transfer
    * completes entirely (for very small responses).
    */
  private def driveUntilHeaders(
      multi: CurlMultiHandle,
      curl: CurlHandle
  )(implicit z: Zone): Unit = {
    val runningHandles: Ptr[CInt] = alloc[CInt](1)
    !runningHandles = 1
    val code: Ptr[Long] = alloc[Long](1)
    !code = 0L

    while (!runningHandles > 0) {
      AbstractCurlBackend.throwIfInterrupted()
      val mc = multi.perform(runningHandles)
      if (mc != CurlMCode.Ok)
        throw new RuntimeException(s"curl_multi_perform failed: $mc")

      // Check if response code is available (headers received)
      val _ = curl.info(ResponseCode, code)
      if (!code > 0L) return // headers received

      if (!runningHandles == 0) return // transfer complete (very small response)

      // Wait for activity
      val pc = multi.poll(AbstractCurlBackend.InterruptCheckIntervalMs, null)
      if (pc != CurlMCode.Ok)
        throw new RuntimeException(s"curl_multi_poll failed in driveUntilHeaders: $pc")
    }
  }

  /** Drains the remaining response body by driving curl_multi to completion. Used for the non-streaming fallback path
    * (e.g., error responses).
    */
  private def driveToCompletion(multi: CurlMultiHandle)(implicit z: Zone): Unit = {
    val runningHandles: Ptr[CInt] = alloc[CInt](1)
    !runningHandles = 1

    while (!runningHandles > 0) {
      AbstractCurlBackend.throwIfInterrupted()
      val mc = multi.perform(runningHandles)
      if (mc != CurlMCode.Ok)
        throw new RuntimeException(s"curl_multi_perform failed in driveToCompletion: $mc")
      if (!runningHandles > 0) {
        val pc = multi.poll(AbstractCurlBackend.InterruptCheckIntervalMs, null)
        if (pc != CurlMCode.Ok)
          throw new RuntimeException(s"curl_multi_poll failed in driveToCompletion: $pc")
      }
    }
  }

  /** Recursively resolves ResponseAsFromMetadata and MappedResponseAs to find the concrete "leaf" response type,
    * evaluating metadata conditions along the way.
    */
  private def resolveResponseAs[T](
      delegate: GenericResponseAs[T, ?],
      meta: ResponseMetadata
  ): GenericResponseAs[?, ?] = delegate match {
    case rfm: ResponseAsFromMetadata[_, _] => resolveResponseAs(rfm(meta), meta)
    case MappedResponseAs(raw, _, _)       => resolveResponseAs(raw, meta)
    case other                             => other
  }

  /** Checks whether a resolved (leaf) response type is a direct InputStream response. */
  private def isDirectInputStreamResponse(resolved: GenericResponseAs[?, ?]): Boolean =
    resolved match {
      case ResponseAsInputStream(_) | ResponseAsInputStreamUnsafe => true
      case _                                                      => false
    }

  /** Dispatches an InputStream through the response type chain, applying MappedResponseAs transformations and resolving
    * ResponseAsFromMetadata conditions. This handles the streaming path where we provide a CurlMultiInputStream instead
    * of a pre-buffered String.
    */
  private def dispatchInputStreamResponse[T](
      delegate: GenericResponseAs[T, ?],
      is: InputStream,
      meta: ResponseMetadata
  ): F[T] =
    delegate match {
      case ResponseAsInputStreamUnsafe =>
        monad.unit(is.asInstanceOf[T])

      case ResponseAsInputStream(f) =>
        monad
          .eval(f.asInstanceOf[InputStream => Any](is))
          .ensure(monad.eval(is.close()))
          .asInstanceOf[F[T]]

      case MappedResponseAs(raw, g, _) =>
        dispatchInputStreamResponse(raw, is, meta).flatMap { result =>
          monad.eval(g.asInstanceOf[(Any, ResponseMetadata) => Any](result, meta)).asInstanceOf[F[T]]
        }

      case rfm: ResponseAsFromMetadata[T, _] @unchecked =>
        dispatchInputStreamResponse(rfm(meta), is, meta)

      case ResponseAsBoth(l, _) =>
        // An InputStream is not replayable, so the right side gets None — consistent with
        // how BodyFromResponseAs handles non-replayable bodies in the standard path.
        monad.map(dispatchInputStreamResponse(l, is, meta)) { lr =>
          (lr, None).asInstanceOf[T]
        }

      case _ =>
        // Fallback: drain stream to string and use standard path
        val bytes = readInputStreamToByteArray(is)
        is.close()
        bodyFromResponseAs(ResponseAs(delegate.asInstanceOf[GenericResponseAs[T, Any]]), meta, Left(bytes))
    }

  private def readInputStreamToByteArray(is: InputStream): Array[Byte] = {
    val buffer = new java.io.ByteArrayOutputStream()
    val chunk = new Array[Byte](8192)
    var n = is.read(chunk)
    while (n != -1) {
      buffer.write(chunk, 0, n)
      n = is.read(chunk)
    }
    buffer.toByteArray
  }

  /** Sets the options used by the handlers which read the response into `spaces`. */
  private def setBufferOptions(request: GenericRequest[?, R], curl: CurlHandle, spaces: CurlSpaces)(implicit
      z: Zone
  ): Unit = {
    curl.writeToBuffer()
    curl.option(WriteData, spaces.bodyResp)
    if (request.options.readTimeout.isFinite) curl.option(TimeoutMs, request.options.readTimeout.toMillis)
    curl.option(HeaderData, spaces.headersResp)
    curl.option(Url, request.uri.toString)
    val _ = setMethod(curl, request.method)
  }

  private def setMethod(handle: CurlHandle, method: Method)(implicit z: Zone): F[CurlCode] = {
    val m = method match {
      case Method.GET     => handle.option(HttpGet, true)
      case Method.HEAD    => handle.option(Head, true)
      case Method.POST    => handle.option(Post, true)
      case Method.PUT     => handle.option(CustomRequest, "PUT")
      case Method.DELETE  => handle.option(CustomRequest, "DELETE")
      case Method.OPTIONS => handle.option(RtspRequest, true)
      case Method.PATCH   => handle.option(CustomRequest, "PATCH")
      case Method.CONNECT => handle.option(ConnectOnly, true)
      case Method.TRACE   => handle.option(CustomRequest, "TRACE")
      case Method(m)      => handle.option(CustomRequest, m)
    }
    lift(m)
  }

  private def setRequestBody(curl: CurlHandle, body: GenericRequestBody[R], method: Method)(implicit
      ctx: Context
  ): F[CurlCode] = {
    implicit val z = ctx.zone
    body match { // todo: assign to monad object
      case b: BasicBodyPart =>
        val bytes = basicBodyToBytes(b)
        // PostFieldSize must be set before CopyPostFields, so that the data isn't read up to the first NUL
        lift(curl.option(PostFieldSize, bytes.length.toLong)).flatMap(_ =>
          lift(curl.option(Copypostfields, toCBytes(bytes)))
        )
      case m: MultipartBody[R] =>
        val mime = curl.mime
        m.parts.foreach { case p @ Part(name, partBody, _, headers) =>
          val part = mime.addPart()
          part.withName(name)
          val bytes = basicBodyToBytes(partBody)
          part.withData(toCBytes(bytes), bytes.length.toLong)
          p.fileName.foreach(part.withFileName(_))
          p.contentType.foreach(part.withMimeType(_))

          val otherHeaders = headers.filterNot(_.is(HeaderNames.ContentType))
          if (otherHeaders.nonEmpty) {
            val curlList = ctx.transformHeaders(otherHeaders)
            part.withHeaders(curlList.ptr)
          }
        }
        lift(curl.option(Mimepost, mime))
      case StreamBody(_) =>
        monad.error(new IllegalStateException("CurlBackend does not support stream request body"))
      case NoBody =>
        // POST with empty body might wait for the input on stdin
        if (method.is(Method.POST)) lift(curl.option(PostFields, c""))
        else monad.unit(CurlCode.Ok)
    }
  }

  private def basicBodyToBytes(body: BodyPart[?]): Array[Byte] =
    body match {
      case StringBody(b, encoding, _) => b.getBytes(encoding)
      case ByteArrayBody(b, _)        => b
      case ByteBufferBody(b, _)       =>
        val bytes = new Array[Byte](b.remaining())
        b.duplicate().get(bytes)
        bytes
      case InputStreamBody(b, _) => readInputStreamToByteArray(b)
      case FileBody(f, _)        => Files.readAllBytes(f.toPath)
      case _                     => throw new IllegalArgumentException(s"Unsupported body: $body")
    }

  private def freeSpaces(spaces: CurlSpaces): Unit = {
    free((!spaces.bodyResp)._1)
    free((!spaces.headersResp)._1)
    free(spaces.bodyResp.asInstanceOf[Ptr[CSignedChar]])
    free(spaces.headersResp.asInstanceOf[Ptr[CSignedChar]])
    free(spaces.httpCode.asInstanceOf[Ptr[CSignedChar]])
    free(spaces.errorBuffer)
  }

  /** Copies the bytes to native memory; the result is valid also when `bytes` is empty. */
  private def toCBytes(bytes: Array[Byte])(implicit z: Zone): Ptr[Byte] = {
    val ptr = alloc[Byte](bytes.length + 1)
    if (bytes.nonEmpty) { val _ = memcpy(ptr, bytes.at(0), bytes.length.toCSize) }
    ptr
  }

  /** The bytes written so far to `fetch` by the write callback. */
  private def fetchedBytes(fetch: Ptr[CurlFetch]): Array[Byte] = {
    val bytes = new Array[Byte]((!fetch)._2.toInt)
    if (bytes.nonEmpty) { val _ = memcpy(bytes.at(0), (!fetch)._1, (!fetch)._2) }
    bytes
  }

  private def responseSpace: CurlSpaces = {
    val bodyResp = malloc(sizeof[CurlFetch]).asInstanceOf[Ptr[CurlFetch]]
    (!bodyResp)._1 = calloc(4096.toUInt, sizeof[CChar])
    (!bodyResp)._2 = 0.toUInt
    val headersResp = malloc(sizeof[CurlFetch]).asInstanceOf[Ptr[CurlFetch]]
    (!headersResp)._1 = calloc(4096.toUInt, sizeof[CChar])
    (!headersResp)._2 = 0.toUInt
    val httpCode = malloc(sizeof[Long]).asInstanceOf[Ptr[Long]]
    // Not zone-allocated: on the streaming path the zone is closed before the transfer ends.
    val errorBuffer = calloc(AbstractCurlBackend.CurlErrorSize.toUInt, sizeof[CChar])
    new CurlSpaces(bodyResp, headersResp, httpCode, errorBuffer)
  }

  /** Parses raw header string from curl into a status line and header list.
    *
    * Returns (statusText, headers). The first line is expected to be the HTTP status line (e.g. "HTTP/1.1 200 OK"). The
    * status text is extracted as everything after the status code (the part after the second space), which may be empty
    * (HTTP/2 responses often omit the reason phrase). If headers are empty (e.g. connection failed before any
    * response), returns ("", Nil).
    */
  private def parseHeadersAndStatus(str: String): (String, Seq[Header]) = {
    val lines = str.split("\n").filter(_.trim.nonEmpty)
    if (lines.isEmpty) return ("", Nil)

    val statusLine = lines.head.trim
    // Status line format: "HTTP/1.1 200 OK" or "HTTP/2 200"
    // Extract status text = everything after "HTTP/x.y <code> ", if present
    val statusText = {
      val firstSpace = statusLine.indexOf(' ')
      if (firstSpace < 0) ""
      else {
        val secondSpace = statusLine.indexOf(' ', firstSpace + 1)
        if (secondSpace < 0) ""
        else statusLine.substring(secondSpace + 1).trim
      }
    }

    val headers = Seq(lines.tail*).map { line =>
      val split = line.split(":", 2)
      if (split.size == 2)
        Header(split(0).trim, split(1).trim)
      else
        Header(split(0).trim, "")
    }

    (statusText, headers)
  }

  private lazy val curlUserAgent = "sttp-curl/" + fromCString(CCurl.getVersion())

  private lazy val bodyFromResponseAs = new BodyFromResponseAs[F, Array[Byte], Nothing, Nothing] {
    override protected def withReplayableBody(
        response: Array[Byte],
        replayableBody: Either[Array[Byte], SttpFile]
    ): F[Array[Byte]] = response.unit

    override protected def regularIgnore(response: Array[Byte]): F[Unit] = ().unit

    override protected def regularAsByteArray(response: Array[Byte]): F[Array[Byte]] = response.unit

    override protected def regularAsFile(response: Array[Byte], file: SttpFile): F[SttpFile] =
      monad.unit(file)

    override protected def regularAsInputStream(response: Array[Byte]): F[InputStream] =
      monad.unit(new ByteArrayInputStream(response))

    override protected def regularAsStream(response: Array[Byte]): F[(Nothing, () => F[Unit])] =
      throw new IllegalStateException("CurlBackend does not support streaming responses")

    override protected def handleWS[T](
        responseAs: GenericWebSocketResponseAs[T, ?],
        meta: ResponseMetadata,
        ws: Nothing
    ): F[T] = ws

    override protected def cleanupWhenNotAWebSocket(
        response: Array[Byte],
        e: NotAWebSocketException
    ): F[Unit] = ().unit

    override protected def cleanupWhenGotWebSocket(response: Nothing, e: GotAWebSocketException): F[Unit] = response
  }

  private def lift(code: CurlCode): F[CurlCode] =
    code match {
      case CurlCode.Ok => monad.unit(code)
      case _           => monad.error(new RuntimeException(s"Command failed with status $code"))
    }
}

/** Curl backends that perform the curl operation on the calling thread. Interrupting that thread cancels the request
  * with an [[InterruptedException]].
  */
abstract class AbstractSyncCurlBackend[F[_]](_monad: MonadError[F], verbose: Boolean)
    extends AbstractCurlBackend[F](_monad, verbose) {
  override def performCurl(c: CurlHandle): F[CurlCode.CurlCode] = monad.unit(performInterruptibly(c))

  // using the multi interface, so that the transfer can be stopped between polls
  private def performInterruptibly(c: CurlHandle): CurlCode.CurlCode = {
    val multi = CurlApi.multiInit
    val addResult = multi.addHandle(c)
    if (addResult != CurlMCode.Ok) {
      multi.cleanup()
      throw new RuntimeException(s"curl_multi_add_handle failed: $addResult")
    }
    try {
      val runningHandles = stackalloc[CInt]()
      !runningHandles = 1
      while (!runningHandles > 0) {
        AbstractCurlBackend.throwIfInterrupted()
        val mc = multi.perform(runningHandles)
        if (mc != CurlMCode.Ok) throw new RuntimeException(s"curl_multi_perform failed: $mc")
        if (!runningHandles > 0) {
          val pc = multi.poll(AbstractCurlBackend.InterruptCheckIntervalMs, null)
          if (pc != CurlMCode.Ok) throw new RuntimeException(s"curl_multi_poll failed: $pc")
        }
      }
      val result = multi.infoReadResult(null)
      if (result < 0) throw new RuntimeException("curl transfer finished without a result")
      CurlCode(result)
    } finally {
      val _ = multi.removeHandle(c)
      multi.cleanup()
    }
  }
}

object AbstractCurlBackend {

  /** The longest time a request might continue after the thread that sends it is interrupted. Polls return early when
    * there's network activity, so this only adds wake-ups while a transfer is idle.
    */
  private[curl] val InterruptCheckIntervalMs = 100

  private[curl] def throwIfInterrupted(): Unit =
    if (Thread.interrupted()) throw new InterruptedException()

  /** libcurl's CURL_ERROR_SIZE: the required size of the CURLOPT_ERRORBUFFER buffer. */
  private[curl] val CurlErrorSize = 256

  /** Maps the code of a failed transfer to an exception classified by
    * [[SttpClientException.defaultExceptionToSttpClientException]]. The message contains the code, its name, and
    * libcurl's description of the error: the one written to `errorBuffer` (CURLOPT_ERRORBUFFER), or the generic one for
    * the code if the buffer is empty.
    */
  private[curl] def transferException(code: Int, errorBuffer: CString): Exception = {
    val curlCode = CurlCode.values.find(_.id == code)
    val fromBuffer = if (errorBuffer == null) "" else fromCString(errorBuffer).trim
    val detail = if (fromBuffer.nonEmpty) fromBuffer else fromCString(CCurl.easyStrerror(code)).trim
    val msg = transferErrorMessage(code, curlCode.map(_.toString), detail)
    curlCode match {
      case Some(CurlCode.OperationTimedOut)                                 => new SocketTimeoutException(msg)
      case Some(CurlCode.CouldntResolveHost | CurlCode.CouldntResolveProxy) => new UnknownHostException(msg)
      case Some(CurlCode.CouldntConnect)                                    => new ConnectException(msg)
      case Some(CurlCode.UnsupportedProtocol | CurlCode.UrlMalformat)       => new MalformedURLException(msg)
      case Some(CurlCode.BadContentEncoding)                                => new UnsupportedEncodingException(msg)
      case _                                                                => new IOException(msg)
    }
  }

  /** E.g. `curl error 7 (COULDNT_CONNECT): Failed to connect to localhost port 7918`. */
  private[curl] def transferErrorMessage(code: Int, name: Option[String], detail: String): String = {
    val namePart = name.fold("")(n => s" ($n)")
    val detailPart = if (detail.isEmpty) "" else s": $detail"
    s"curl error $code$namePart$detailPart"
  }
}
