package sttp.client3.logging

import org.scalatest.LoneElement
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import sttp.capabilities.{Effect, WebSockets}
import sttp.client3._
import sttp.client3.testing.SttpBackendStub

import scala.collection.mutable.ListBuffer
import scala.concurrent.duration.Duration

class LoggingBackendTest extends AnyFunSuite with Matchers with LoneElement {
  private val body = "response body"

  private class RecordingBackend(stub: SttpBackend[Identity, WebSockets])
      extends DelegateSttpBackend[Identity, WebSockets](stub) {
    val receivedResponseAs = ListBuffer[ResponseAs[_, _]]()

    override def send[T, R >: WebSockets with Effect[Identity]](request: Request[T, R]): Response[T] = {
      receivedResponseAs += request.response
      stub.send(request)
    }
  }

  private class RecordingLog extends Log[Identity] {
    val loggedBodies = ListBuffer[Option[String]]()
    val exceptions = ListBuffer[Exception]()

    override def beforeRequestSend(request: Request[_, _]): Unit = ()
    override def response(
        request: Request[_, _],
        response: Response[_],
        responseBody: Option[String],
        elapsed: Option[Duration]
    ): Unit = loggedBodies += responseBody
    override def requestException(request: Request[_, _], elapsed: Option[Duration], e: Exception): Unit =
      exceptions += e
  }

  private def setup(stub: SttpBackendStub[Identity, WebSockets]) = {
    val delegate = new RecordingBackend(stub)
    val log = new RecordingLog
    (delegate, log, LoggingBackend(delegate, log, includeTiming = false, logResponseBody = true))
  }

  private val request = basicRequest.get(uri"http://example.org")

  test("should not read the body as a string when disabled per-request") {
    val (delegate, log, backend) = setup(SttpBackendStub.synchronous.whenAnyRequest.thenRespond(body))
    val r = request.logSettings(logResponseBody = Some(false))

    val response = r.send(backend)

    delegate.receivedResponseAs.loneElement should be theSameInstanceAs r.response
    log.loggedBodies.toList shouldBe List(None)
    response.body shouldBe Right(body)
  }

  test("should log the body by default") {
    val (delegate, log, backend) = setup(SttpBackendStub.synchronous.whenAnyRequest.thenRespond(body))

    val response = request.send(backend)

    delegate.receivedResponseAs.loneElement shouldBe a[ResponseAsBoth[_, _, _]]
    log.loggedBodies.toList shouldBe List(Some(body))
    response.body shouldBe Right(body)
  }

  test("should log the body when enabled per-request") {
    val (delegate, log, backend) = setup(SttpBackendStub.synchronous.whenAnyRequest.thenRespond(body))

    val response = request.logSettings(logResponseBody = Some(true)).send(backend)

    delegate.receivedResponseAs.loneElement shouldBe a[ResponseAsBoth[_, _, _]]
    log.loggedBodies.toList shouldBe List(Some(body))
    response.body shouldBe Right(body)
  }

  test("should log and propagate exceptions when the body logging is disabled per-request") {
    val e = new IllegalStateException("boom")
    val (_, log, backend) = setup(SttpBackendStub.synchronous.whenAnyRequest.thenRespond(throw e))

    the[IllegalStateException] thrownBy request.logSettings(logResponseBody = Some(false)).send(backend) shouldBe e
    log.exceptions.toList shouldBe List(e)
  }
}
