package sttp.client4.internal

import java.io.{EOFException, FilterInputStream, IOException, InputStream}
import java.util.zip.GZIPInputStream

/** Creates GZIPInputStream instances that handle empty streams gracefully, replacing exception-based control flow
  * regarding EOFException with a more principled approach.
  *
  * It addresses a scenario where some HTTP servers may omit the Content-Length header for empty responses with status
  * code 202 (Accepted), preventing issues when content length cannot be determined in advance.
  */
private[client4] object SafeGZIPInputStream {

  /** Creates a new SafeGZIPInputStream instance.
    *
    * @param in
    *   The input stream to wrap
    * @param bufferSize
    *   The buffer size to use for the GZIP stream (default: 512)
    * @return
    *   A new SafeGZIPInputStream instance
    */
  def apply(in: InputStream, bufferSize: Int = 512): SafeGZIPInputStream = new SafeGZIPInputStream(in, bufferSize)

  /** Used as a fallback when the input stream is empty.
    */
  private lazy val noOpStream: InputStream = new InputStream {
    val endOfStream: Int = -1
    override def read(): Int = endOfStream
    override def read(b: Array[Byte], off: Int, len: Int): Int = endOfStream
  }
}

/** A safe wrapper for GZIPInputStream that handles empty streams gracefully. Prevents EOFException when reading empty
  * GZIP streams by falling back to a no-op stream. All other exceptions are propagated as-is.
  *
  * Creating an instance doesn't read from `in`; the gzip header is read (and validated) on the first read.
  *
  * @param in
  *   The input stream to wrap
  * @param bufferSize
  *   The buffer size to use for the GZIP stream
  */
private[client4] class SafeGZIPInputStream(in: InputStream, bufferSize: Int) extends FilterInputStream(in) {
  // Created on first read, as creating a GZIPInputStream blocks until the gzip header is read. Constructing this stream
  // might happen on a non-blocking thread, which might also be needed to deliver the response body (#3108).
  private var stream: InputStream = _
  private var closed = false

  private def gzipStream(): InputStream = {
    if (closed) throw new IOException("Stream closed")
    if (stream == null) {
      stream =
        try {
          new GZIPInputStream(in, bufferSize)
        } catch {
          case _: EOFException => SafeGZIPInputStream.noOpStream
        }
    }
    stream
  }

  override def read(): Int = gzipStream().read()

  override def read(b: Array[Byte], off: Int, len: Int): Int = gzipStream().read(b, off, len)

  override def close(): Unit = {
    closed = true
    if (stream != null) stream.close()
    super.close()
  }
}
