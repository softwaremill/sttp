package sttp.client4.wrappers

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import sttp.client4._
import sttp.model.Uri

class CookieStorageTest extends AnyFunSuite with Matchers {
  private def names(cs: Seq[(String, String)]) = cs.map(_._1).toSet

  test("stores a host-only cookie and sends it back to the same host") {
    val storage = CookieStorage.empty.setFromSetCookieHeaders(uri"https://example.com/a", List("s=1"))
    names(storage.cookiesFor(uri"https://example.com/b")) shouldBe Set("s")
  }

  test("does not send a host-only cookie to a subdomain") {
    val storage = CookieStorage.empty.setFromSetCookieHeaders(uri"https://example.com/", List("s=1"))
    storage.cookiesFor(uri"https://sub.example.com/") shouldBe empty
  }

  test("sends a domain cookie to matching subdomains, but not to unrelated domains") {
    val storage =
      CookieStorage.empty.setFromSetCookieHeaders(uri"https://example.com/", List("s=1; Domain=example.com"))
    names(storage.cookiesFor(uri"https://sub.example.com/")) shouldBe Set("s")
    storage.cookiesFor(uri"https://other.com/") shouldBe empty
  }

  test("rejects a cookie whose domain does not match the setting host") {
    val storage = CookieStorage.empty.setFromSetCookieHeaders(uri"https://example.com/", List("s=1; Domain=evil.com"))
    storage.isEmpty shouldBe true
  }

  test("normalizes the cookie domain (leading dot, case)") {
    val storage =
      CookieStorage.empty.setFromSetCookieHeaders(uri"https://example.com/", List("s=1; Domain=.EXAMPLE.com"))
    names(storage.cookiesFor(uri"https://sub.example.com/")) shouldBe Set("s")
  }

  test("respects the cookie path, requiring a path-segment boundary") {
    val storage = CookieStorage.empty.setFromSetCookieHeaders(uri"https://example.com/admin", List("s=1; Path=/admin"))
    names(storage.cookiesFor(uri"https://example.com/admin/x")) shouldBe Set("s")
    storage.cookiesFor(uri"https://example.com/administrator") shouldBe empty // prefix, but not a segment boundary
    storage.cookiesFor(uri"https://example.com/public") shouldBe empty
  }

  test("defaults a path-less cookie to the setting request's directory (RFC 6265 5.1.4)") {
    val storage = CookieStorage.empty.setFromSetCookieHeaders(uri"https://example.com/admin/page", List("s=1"))
    names(storage.cookiesFor(uri"https://example.com/admin/other")) shouldBe Set("s")
    storage.cookiesFor(uri"https://example.com/elsewhere") shouldBe empty
  }

  test("does not send a secure cookie over http") {
    val storage = CookieStorage.empty.setFromSetCookieHeaders(uri"https://example.com/", List("s=1; Secure"))
    storage.cookiesFor(uri"http://example.com/") shouldBe empty
    names(storage.cookiesFor(uri"https://example.com/")) shouldBe Set("s")
  }

  test("a later cookie with the same name/domain/path overwrites the earlier one") {
    val storage = CookieStorage.empty
      .setFromSetCookieHeaders(uri"https://example.com/", List("s=1"))
      .setFromSetCookieHeaders(uri"https://example.com/", List("s=2"))
    storage.cookiesFor(uri"https://example.com/") shouldBe Seq("s" -> "2")
  }

  test("a cookie with Max-Age <= 0 removes a matching stored cookie") {
    val storage = CookieStorage.empty
      .setFromSetCookieHeaders(uri"https://example.com/", List("s=1"))
      .setFromSetCookieHeaders(uri"https://example.com/", List("s=; Max-Age=0"))
    storage.isEmpty shouldBe true
  }

  test("rejects a cookie for a single-label domain, such as a top-level domain") {
    val storage = CookieStorage.empty.setFromSetCookieHeaders(uri"https://evil.com/", List("s=1; Domain=com"))
    storage.isEmpty shouldBe true
  }

  test("rejects a cookie for a single-label domain written with a trailing dot") {
    val storage = CookieStorage.empty.setFromSetCookieHeaders(uri"https://evil.com./", List("s=1; Domain=com."))
    storage.isEmpty shouldBe true
  }

  test("treats a cookie for a single-label domain equal to the host as host-only") {
    val storage = CookieStorage.empty.setFromSetCookieHeaders(uri"http://localhost/", List("s=1; Domain=localhost"))
    names(storage.cookiesFor(uri"http://localhost/")) shouldBe Set("s")
    storage.cookiesFor(uri"http://a.localhost/") shouldBe empty
  }

  // known limitation: no public suffix list, see the CookieStorage scaladoc
  test("by default, accepts a cookie for a multi-label public suffix") {
    val storage = CookieStorage.empty.setFromSetCookieHeaders(uri"https://evil.co.uk/", List("s=1; Domain=co.uk"))
    names(storage.cookiesFor(uri"https://victim.co.uk/")) shouldBe Set("s")
  }

  private val coUkIsPublicSuffix: String => Boolean = _ == "co.uk"

  test("rejects a cookie for a domain which the public suffix predicate matches") {
    val storage = CookieStorage.empty
      .withPublicSuffixes(coUkIsPublicSuffix)
      .setFromSetCookieHeaders(uri"https://evil.co.uk/", List("s=1; Domain=co.uk"))
    storage.isEmpty shouldBe true
  }

  test("accepts a cookie for a domain below one which the public suffix predicate matches") {
    val storage = CookieStorage.empty
      .withPublicSuffixes(coUkIsPublicSuffix)
      .setFromSetCookieHeaders(uri"https://login.example.co.uk/", List("s=1; Domain=example.co.uk"))
    names(storage.cookiesFor(uri"https://www.example.co.uk/")) shouldBe Set("s")
  }

  test("keeps the public suffix predicate when updating the storage") {
    val storage = CookieStorage.empty
      .withPublicSuffixes(coUkIsPublicSuffix)
      .setFromSetCookieHeaders(uri"https://example.com/", List("a=1"))
      .setFromSetCookieHeaders(uri"https://evil.co.uk/", List("s=1; Domain=co.uk"))
    storage.cookiesFor(uri"https://victim.co.uk/") shouldBe empty
  }

  test("keeps the stored cookies when setting the public suffix predicate") {
    val storage = CookieStorage.empty
      .setFromSetCookieHeaders(uri"https://login.example.com/", List("s=1; Domain=example.com"))
      .withPublicSuffixes(coUkIsPublicSuffix)
    names(storage.cookiesFor(uri"https://www.example.com/")) shouldBe Set("s")
  }

  test("treats a cookie for a public suffix equal to the host as host-only") {
    val storage = CookieStorage.empty
      .withPublicSuffixes(coUkIsPublicSuffix)
      .setFromSetCookieHeaders(uri"https://co.uk/", List("s=1; Domain=co.uk"))
    names(storage.cookiesFor(uri"https://co.uk/")) shouldBe Set("s")
    storage.cookiesFor(uri"https://victim.co.uk/") shouldBe empty
  }

  test("does not send a stored cookie for a domain which a later set public suffix predicate matches") {
    val storage = CookieStorage.empty
      .setFromSetCookieHeaders(uri"https://evil.co.uk/", List("s=1; Domain=co.uk"))
      .withPublicSuffixes(coUkIsPublicSuffix)
    storage.cookiesFor(uri"https://victim.co.uk/") shouldBe empty
    names(storage.cookiesFor(uri"https://co.uk/")) shouldBe Set("s")
  }

  test("does not send a stored cookie for a trailing-dot domain which a later set public suffix predicate matches") {
    val storage = CookieStorage.empty
      .setFromSetCookieHeaders(uri"https://evil.co.uk./", List("s=1; Domain=co.uk."))
      .withPublicSuffixes(coUkIsPublicSuffix)
    storage.cookiesFor(uri"https://victim.co.uk./") shouldBe empty
  }

  test("does not pass an IP address to the public suffix predicate") {
    var calls = List.empty[String]
    CookieStorage.empty
      .setFromSetCookieHeaders(uri"http://10.0.0.1/", List("s=1; Domain=10.0.0.1"))
      .withPublicSuffixes { d => calls = d :: calls; false }
      .setFromSetCookieHeaders(uri"http://10.0.0.1/", List("t=1; Domain=10.0.0.1"))
    calls shouldBe empty
  }

  test("passes the normalized domain to the public suffix predicate") {
    val storage = CookieStorage.empty
      .withPublicSuffixes(coUkIsPublicSuffix)
      .setFromSetCookieHeaders(uri"https://evil.co.uk./", List("s=1; Domain=.CO.UK."))
    storage.isEmpty shouldBe true
  }

  test("passes a Unicode domain to the public suffix predicate in its ASCII form") {
    val storage = CookieStorage.empty
      .withPublicSuffixes(_ == "xn--bcher-kva.de")
      .setFromSetCookieHeaders(Uri.unsafeParse("https://login.b\u00FCcher.de/"), List("s=1; Domain=b\u00FCcher.de"))
    storage.isEmpty shouldBe true
  }

  test("does not domain-match an IPv4 address by suffix") {
    val storage = CookieStorage.empty.setFromSetCookieHeaders(uri"http://127.0.0.1/", List("s=1; Domain=0.0.1"))
    storage.isEmpty shouldBe true
  }

  test("does not domain-match a shortened IPv4 address by suffix") {
    val storage = CookieStorage.empty.setFromSetCookieHeaders(uri"http://127.0.1/", List("s=1; Domain=0.1"))
    storage.isEmpty shouldBe true
  }

  test("does not domain-match a hex IPv4 address by suffix") {
    val storage = CookieStorage.empty.setFromSetCookieHeaders(uri"http://127.0.0.0xa/", List("s=1; Domain=0.0.0xa"))
    storage.isEmpty shouldBe true
  }

  test("does not domain-match an IPv4 address written with Unicode characters by suffix") {
    // \u3002 is an ideographic full stop; requests are sent to the ASCII form, 127.0.0.1 and 10.0.0.1
    val storage = CookieStorage.empty
      .setFromSetCookieHeaders(Uri.unsafeParse("http://127.0.0\u30021/"), List("s=1; Domain=0.0\u30021"))
    storage.cookiesFor(Uri.unsafeParse("http://10.0.0\u30021/")) shouldBe empty
  }

  test("does not domain-match an IPv4 address with a trailing dot by suffix") {
    val storage = CookieStorage.empty.setFromSetCookieHeaders(uri"http://127.0.0.1./", List("s=1; Domain=0.0.1."))
    storage.isEmpty shouldBe true
  }

  test("rejects a domain that could only suffix-match a bracketed IPv6 host") {
    // the parsed host of an IPv6 address with an embedded IPv4 one keeps the brackets
    val storage =
      CookieStorage.empty.setFromSetCookieHeaders(uri"http://[::ffff:10.0.0.1]/", List("s=1; Domain=0.0.1]"))
    storage.isEmpty shouldBe true
  }

  test("sends a cookie for a domain equal to the IP address host only to that host") {
    val storage = CookieStorage.empty.setFromSetCookieHeaders(uri"http://10.0.0.1/", List("s=1; Domain=10.0.0.1"))
    names(storage.cookiesFor(uri"http://10.0.0.1/")) shouldBe Set("s")
    storage.cookiesFor(uri"http://1.10.0.0.1/") shouldBe empty
  }

  test("stores and sends a host-only cookie for an IPv6 host") {
    for (uri <- List(uri"http://[::1]/", uri"http://[::ffff:10.0.0.1]/")) {
      val storage = CookieStorage.empty.setFromSetCookieHeaders(uri, List("s=1"))
      names(storage.cookiesFor(uri)) shouldBe Set("s")
    }
  }

  test("domain-matches host names containing digits, also in the top-level domain") {
    val storage = CookieStorage.empty
      .setFromSetCookieHeaders(uri"https://login1.example.xn--p1ai/", List("s=1; Domain=example.xn--p1ai"))
    names(storage.cookiesFor(uri"https://www2.example.xn--p1ai/")) shouldBe Set("s")
  }

  test("domain-matches a Unicode domain against a Unicode host") {
    val storage = CookieStorage.empty
      .setFromSetCookieHeaders(Uri.unsafeParse("https://login.b\u00FCcher.de/"), List("s=1; Domain=b\u00FCcher.de"))
    names(storage.cookiesFor(Uri.unsafeParse("https://www.b\u00FCcher.de/"))) shouldBe Set("s")
  }

  test("does not throw for a host which cannot be converted to ASCII") {
    // a label longer than 63 characters is rejected by IDNA on JVM and Native
    val uri = Uri.unsafeParse(s"http://${"a" * 64}.com/")
    noException shouldBe thrownBy(CookieStorage.empty.setFromSetCookieHeaders(uri, List("s=1")).cookiesFor(uri))
  }

  test("domain-matches a host name with a trailing dot") {
    val storage = CookieStorage.empty
      .setFromSetCookieHeaders(uri"https://login.example.com./", List("s=1; Domain=example.com."))
    names(storage.cookiesFor(uri"https://www.example.com./")) shouldBe Set("s")
  }

  test("rejects a cookie whose domain contains a port") {
    // on JS, converting the domain to ASCII drops the port, so only the invalid characters check rejects it
    val storage =
      CookieStorage.empty.setFromSetCookieHeaders(uri"https://example.com/", List("s=1; Domain=example.com:8080"))
    storage.isEmpty shouldBe true
  }

  test("rejects a cookie whose domain contains whitespace") {
    // on JS, converting the domain to ASCII drops tabs, so only the invalid characters check rejects it
    val storage =
      CookieStorage.empty.setFromSetCookieHeaders(uri"https://example.com/", List("s=1; Domain=exa\tmple.com"))
    storage.isEmpty shouldBe true
  }

  test("accepts a cookie for a domain as long as a host name can be, but rejects a longer one") {
    def storageFor(labels: Int) = {
      val host = List.fill(labels)("a" * 60).mkString(".") + ".com"
      CookieStorage.empty.setFromSetCookieHeaders(Uri.unsafeParse(s"https://$host/"), List(s"s=1; Domain=$host"))
    }
    storageFor(4).isEmpty shouldBe false // 247 characters
    storageFor(5).isEmpty shouldBe true // 308 characters
  }

  test("stores and sends cookies for a URI whose query can't be parsed back from its serialized form") {
    val uri = uri"https://example.com/".addQuerySegment(Uri.QuerySegment.Plain("a%zz", identity))
    val storage = CookieStorage.empty.setFromSetCookieHeaders(uri, List("s=1"))
    names(storage.cookiesFor(uri)) shouldBe Set("s")
  }

  test("sends a cookie set by a subdomain for its parent domain to a sibling subdomain") {
    val storage =
      CookieStorage.empty.setFromSetCookieHeaders(uri"https://login.example.com/", List("s=1; Domain=example.com"))
    names(storage.cookiesFor(uri"https://www.example.com/")) shouldBe Set("s")
  }
}
