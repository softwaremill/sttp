package sttp.client4
package curl

import org.scalatest.BeforeAndAfterAll
import org.scalatest.TryValues._
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import sttp.model.StatusCode

import java.io.{BufferedReader, InputStreamReader}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import scala.util.Try

class CurlCaFileTest extends AnyFreeSpec with Matchers with BeforeAndAfterAll {
  // Exercise a CA file whose absolute path contains spaces.
  private lazy val dir = Files.createTempDirectory("sttp curl ca ")
  private def caFile = dir.resolve("ca.pem")
  private var server: Option[Process] = None
  private var port = 0
  private var unsupportedOpenssl: Option[String] = None

  private def request = {
    unsupportedOpenssl.foreach(cancel(_))
    basicRequest.get(uri"https://127.0.0.1:$port/")
  }

  "a curl backend configured with a CA file" - {
    "trusts the server with its CA using CurlBackend" in {
      request.send(CurlBackend(caFile = Some(caFile))).code shouldBe StatusCode.Ok
    }

    "trusts the server with its CA using CurlTryBackend" in {
      request.send(CurlTryBackend(caFile = Some(caFile))).success.value.code shouldBe StatusCode.Ok
    }

    "rejects an unrelated CA" in {
      val backend = CurlTryBackend(caFile = Some(dir.resolve("other.pem")))
      request.send(backend).failure.exception.getCause.getMessage should include("(PEER_FAILED_VERIFICATION)")
    }

    "rejects the server without a CA file" in {
      val r = request // outside intercept, so that a cancellation isn't caught
      val error = intercept[SttpClientException.ReadException](r.send(CurlBackend()))
      error.getCause.getMessage should include("(PEER_FAILED_VERIFICATION)")
    }

    "rejects a hostname mismatch" in {
      val wrongHost = request.get(uri"https://localhost:$port/")
      val error = intercept[SttpClientException.ReadException](wrongHost.send(CurlBackend(caFile = Some(caFile))))
      error.getCause.getMessage should include("(PEER_FAILED_VERIFICATION)")
    }

    "applies the CA file to a streamed InputStream response" in {
      request.response(asInputStreamAlways(_.read())).send(CurlBackend(caFile = Some(caFile))).body should be >= 0
    }
  }

  private def openssl(args: Seq[String]): ProcessBuilder =
    new ProcessBuilder(("openssl" +: args)*).directory(dir.toFile)

  private def run(args: Seq[String]): Unit = {
    val exit = openssl(args).redirectError(ProcessBuilder.Redirect.INHERIT).start().waitFor()
    if (exit != 0) fail(s"openssl ${args.head} exited with $exit")
  }

  private def requestCertificate(name: String, output: String, options: Seq[String]): Unit = {
    val key = Seq("-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes")
    val files = Seq("-subj", s"/CN=$name", "-keyout", s"$name.key", "-out", output)
    run(Seq("req") ++ key ++ files ++ options)
  }

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    unsupportedOpenssl = checkOpenssl()
    if (unsupportedOpenssl.isEmpty) startServer()
  }

  /** The setup relies on OpenSSL 1.1.1+ command-line options, which e.g. LibreSSL doesn't support. */
  private def checkOpenssl(): Option[String] =
    Try {
      val process = openssl(Seq("version")).start()
      val version = new BufferedReader(new InputStreamReader(process.getInputStream, UTF_8)).readLine()
      val _ = process.waitFor()
      version
    }.toOption.flatMap(Option(_)) match {
      case Some(v) if v.startsWith("OpenSSL ") && !v.startsWith("OpenSSL 1.0") && !v.startsWith("OpenSSL 1.1.0") => None
      case other => Some(s"Requires OpenSSL 1.1.1+ on PATH, found: ${other.getOrElse("none")}")
    }

  private def startServer(): Unit = {
    val root = Seq("-x509", "-days", "1", "-addext", "basicConstraints=critical,CA:TRUE")
    requestCertificate("ca", "ca.pem", root)
    requestCertificate("other", "other.pem", root)
    requestCertificate("server", "server.csr", Nil)
    val _ = Files.write(dir.resolve("extensions"), "subjectAltName=IP:127.0.0.1\n".getBytes(UTF_8))
    val issuer = Seq("-CA", "ca.pem", "-CAkey", "ca.key", "-set_serial", "1", "-days", "1")
    run(Seq("x509", "-req", "-in", "server.csr") ++ issuer ++ Seq("-extfile", "extensions", "-out", "server.pem"))

    val listen = Seq("s_server", "-accept", "127.0.0.1:0", "-www", "-no_dhe", "-ign_eof")
    val process = openssl(listen ++ Seq("-cert", "server.pem", "-key", "server.key"))
      .redirectError(dir.resolve("server.log").toFile)
      .start()
    server = Some(process)
    val reader = new BufferedReader(new InputStreamReader(process.getInputStream, UTF_8))
    val listening =
      Option(reader.readLine()).getOrElse(fail(new String(Files.readAllBytes(dir.resolve("server.log")), UTF_8)))
    port = listening.stripPrefix("ACCEPT 127.0.0.1:").toInt
  }

  override protected def afterAll(): Unit =
    try {
      server.foreach { process =>
        val _ = process.destroyForcibly().waitFor()
        process.getInputStream.close()
      }
    } finally {
      try {
        dir.toFile.listFiles().foreach(f => Files.delete(f.toPath))
        Files.delete(dir)
      } finally super.afterAll()
    }
}
