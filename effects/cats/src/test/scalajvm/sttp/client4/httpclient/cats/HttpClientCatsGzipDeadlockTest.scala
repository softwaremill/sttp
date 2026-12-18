package sttp.client4.httpclient.cats

import cats.effect.IO
import cats.effect.unsafe.IORuntime
import cats.effect.unsafe.IORuntimeConfig
import cats.syntax.all._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sttp.client4._

import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.zip.GZIPOutputStream
import scala.concurrent.duration._
import scala.util.Try

// https://github.com/softwaremill/sttp/issues/3108
class HttpClientCatsGzipDeadlockTest extends AnyFlatSpec with Matchers {
  private val computeThreads = 2
  private val requests = 4

  "HttpClientCatsBackend" should "not deadlock when gzip bodies arrive after the headers" in {
    val (compute, _, shutdownCompute) = IORuntime.createWorkStealingComputeThreadPool(threads = computeThreads)
    val (blocking, shutdownBlocking) = IORuntime.createDefaultBlockingExecutionContext()
    val (scheduler, shutdownScheduler) = IORuntime.createDefaultScheduler()
    implicit val runtime: IORuntime = IORuntime(compute, blocking, scheduler, () => (), IORuntimeConfig())
    val server = startServer()

    val program = HttpClientCatsBackend.resource[IO]().use { backend =>
      val uri = uri"http://localhost:${server.getLocalPort}/"
      List.fill(requests)(basicRequest.get(uri).response(asStringAlways).send(backend).map(_.body)).parSequence
    }

    // the time limit is enforced on the test thread, as a deadlocked runtime can't run IO.timeout
    try program.unsafeRunTimed(10.seconds) shouldBe Some(List.fill(requests)("hello"))
    finally {
      server.close()
      shutdownCompute()
      shutdownBlocking()
      shutdownScheduler()
    }
  }

  /** Responds with gzipped "hello", sending the headers first and the body 300ms later. Uses plain threads, so that it
    * keeps working when the runtime under test is stuck.
    */
  private def startServer(): ServerSocket = {
    val server = new ServerSocket(0)
    daemon(() => while (!server.isClosed) Try(server.accept()).foreach(socket => daemon(() => respond(socket))))
    server
  }

  private def respond(socket: Socket): Unit =
    try {
      skipRequest(socket)
      val body = gzip("hello")
      val headers = s"HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: ${body.length}\r\n\r\n"
      val out = socket.getOutputStream
      out.write(headers.getBytes(US_ASCII))
      out.flush()
      Thread.sleep(300)
      out.write(body)
      out.flush()
    } finally socket.close()

  private def skipRequest(socket: Socket): Unit = {
    val in = socket.getInputStream
    var last4 = 0
    var b = in.read()
    while (b >= 0 && last4 != 0x0d0a0d0a) {
      last4 = (last4 << 8) | b
      if (last4 != 0x0d0a0d0a) b = in.read()
    }
  }

  private def gzip(s: String): Array[Byte] = {
    val bytes = new ByteArrayOutputStream()
    val out = new GZIPOutputStream(bytes)
    out.write(s.getBytes(US_ASCII))
    out.close()
    bytes.toByteArray
  }

  private def daemon(run: Runnable): Unit = {
    val t = new Thread(run)
    t.setDaemon(true)
    t.start()
  }
}
