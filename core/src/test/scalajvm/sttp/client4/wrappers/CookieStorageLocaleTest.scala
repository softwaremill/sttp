package sttp.client4.wrappers

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import sttp.client4._

import java.util.Locale

class CookieStorageLocaleTest extends AnyFunSuite with Matchers {
  // in the Turkish locale, upper-case `I` is lower-cased to a dotless `ı`
  private def inTurkishLocale[T](f: => T): T = {
    val default = Locale.getDefault
    Locale.setDefault(Locale.forLanguageTag("tr-TR"))
    try f
    finally Locale.setDefault(default)
  }

  test("passes an ASCII lower-case domain to the public suffix predicate, regardless of the default locale") {
    inTurkishLocale {
      val storage = CookieStorage.empty
        .withPublicSuffixes(_ == "gov.in")
        .setFromSetCookieHeaders(uri"https://EVIL.GOV.IN/", List("s=1; Domain=GOV.IN"))
      storage.isEmpty shouldBe true
    }
  }

  test("domain-matches upper-case hosts and domains, regardless of the default locale") {
    inTurkishLocale {
      val storage = CookieStorage.empty
        .setFromSetCookieHeaders(uri"https://LOGIN.EXAMPLE.IN/", List("s=1; Domain=EXAMPLE.IN"))
      storage.cookiesFor(uri"https://WWW.EXAMPLE.IN/") shouldBe List("s" -> "1")
    }
  }
}
