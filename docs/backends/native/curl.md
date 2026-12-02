# Scala Native (curl) backend

A Scala Native (0.5.x) backend implemented using [Curl](https://github.com/curl/curl/blob/master/include/curl/curl.h).

To use, add the following dependency to your project:

```
"com.softwaremill.sttp.client4" %%% "core" % "@VERSION@"
```

and initialize one of the backends:

```scala
import sttp.client4.curl.*

val backend = CurlBackend()
val tryBackend = CurlTryBackend()
```

You need to have an environment with Scala Native [setup](https://scala-native.readthedocs.io/en/latest/user/setup.html)
with additionally installed `libcrypto` (included in OpenSSL) and `curl` in version `7.56.0` or newer.

## Custom CA bundle

To verify a service using a private CA, pass a PEM bundle to the backend. This file replaces libcurl's default
CA bundle. Some TLS implementations, including Apple's system libcurl, may still consult the operating system's
trust store.

```scala
import java.nio.file.Paths
import sttp.client4.curl.CurlBackend

val backend = CurlBackend(caFile = Some(Paths.get("service-ca.pem")))
```

`CurlTryBackend`, `CurlCatsBackend` and `CurlZioBackend` accept the same `caFile` parameter. The setting applies to
every request sent using that backend. The backend also clears the compiled-in CA directory where supported. Peer and
hostname verification remain enabled.

## scala-cli example

Try the following example:

```scala
// hello.scala

//> using platform native
//> using dep com.softwaremill.sttp.client4::core_native0.5:@VERSION@

import sttp.client4.*
import sttp.client4.curl.CurlBackend

@main def run(): Unit =
  val backend = CurlBackend()
  println(basicRequest.get(uri"http://httpbin.org/ip").send(backend))
```

## ZIO-based
To use in an sbt project, add the following dependency:

```
"com.softwaremill.sttp.client4" %%% "zio" % @VERSION@
```

Create the backend instance for example via `scoped()`
which will also ensure that acquired resources (if any) are released once out of `Scope`:

```scala
//> using platform native
//> using nativeVersion 0.5.10
//> using scala 3
//> using dep com.softwaremill.sttp.client4::zio::@VERSION@

import sttp.client4.*
import sttp.client4.curl.zio.CurlZioBackend
import zio.*

object Main extends ZIOAppDefault:
  def run = for
    backend <- CurlZioBackend.scoped()
    res <- basicRequest.get(uri"http://httpbin.org/ip").send(backend)
    _ <- Console.printLine(res)    
  yield ()
```