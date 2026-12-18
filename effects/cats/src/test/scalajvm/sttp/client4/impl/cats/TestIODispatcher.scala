package sttp.client4.impl.cats

import cats.effect.IO
import cats.effect.std.Dispatcher
import cats.effect.unsafe.implicits.global
import org.scalatest.{BeforeAndAfterAll, Suite}

import scala.concurrent.duration._

trait TestIODispatcher extends BeforeAndAfterAll { this: Suite =>

  // use a var to avoid initialization error `scala.UninitializedFieldError`
  protected var dispatcher: Dispatcher[IO] = null

  private val (d, shutdownDispatcher) = Dispatcher.parallel[IO].allocated.unsafeRunSync()
  dispatcher = d

  override protected def afterAll(): Unit = {
    // bounded, so that the suite reports failures when a test leaves the runtime deadlocked
    val _ = shutdownDispatcher.unsafeRunTimed(10.seconds)
    super.afterAll()
  }
}
