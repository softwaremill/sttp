package sttp.client4.wrappers

import sttp.attributes.AttributeKey
import sttp.model.Uri

import scala.util.Try

/** An immutable cookie jar.
  *
  * Collects cookies received in `Set-Cookie` response headers and determines which of them should be sent with a
  * request to a given URI, applying a subset of the [[https://www.rfc-editor.org/rfc/rfc6265 RFC 6265]] rules:
  * domain-matching, path-matching and the `Secure` attribute.
  *
  * '''Warning:''' by default, the public suffix list is not consulted, so a host such as `evil.co.uk` can set cookies
  * for `co.uk`, which are then sent to `victim.co.uk`. Use [[withPublicSuffixes]] to plug in a public suffix list.
  *
  * Intended use: attach a storage to a request using [[sttp.client4.PartialRequestBuilder.cookieStorage]]. The
  * [[FollowRedirectsBackend]] (applied to all backends by default) then, for each request in a redirect chain, sends
  * the matching stored cookies and threads an updated storage through to the next request. This makes cookies set via
  * `Set-Cookie` during a redirect chain visible to subsequent requests in that chain - which otherwise doesn't happen,
  * as the `Cookie` header is a sensitive header, stripped when following redirects.
  *
  * Cookies are represented as plain name/value pairs rather than [[sttp.model.headers.CookieWithMeta]]. That type is
  * available on all platforms, but its `Set-Cookie` rendering and parsing reach `java.time` date formatting (for
  * `Expires`, via `ZoneId`/`DateTimeFormatter`), a subset of `java.time` not supported on Scala Native; referencing it
  * from this shared code pulls those symbols in and breaks the Native link. Time-based expiry (`Max-Age` > 0,
  * `Expires`) is not tracked anyway, as the storage has no notion of the current time; a `Set-Cookie` with `Max-Age` <=
  * 0 removes a matching cookie, so a server can still clear cookies within a chain.
  */
final class CookieStorage private (
    private val entries: Map[CookieStorage.Key, CookieStorage.Stored],
    isPublicSuffix: String => Boolean
) {
  import CookieStorage._

  /** A copy of this storage, which treats a `Domain` attribute as a public suffix (such as `co.uk`) when
    * `isPublicSuffix` returns `true` for it. A cookie for a public suffix is rejected, unless the suffix equals the
    * setting host; then, the cookie is host-only (RFC 6265, 5.3 step 5). Single-label domains (such as `com`) are
    * always treated as public suffixes; by default, no other domain is.
    *
    * Already stored cookies for a public suffix are then only sent to the suffix itself, as if they were host-only.
    *
    * The predicate receives a lower-case, ASCII (punycode) domain, without leading or trailing dots, and shouldn't
    * throw exceptions.
    */
  def withPublicSuffixes(isPublicSuffix: String => Boolean): CookieStorage = {
    val updated = entries.map {
      case (key, stored) if !stored.hostOnly && treatedAsPublicSuffix(key.domain, isPublicSuffix) =>
        key -> stored.copy(hostOnly = true)
      case entry => entry
    }
    new CookieStorage(updated, isPublicSuffix)
  }

  /** A new storage updated with the cookies parsed from the `Set-Cookie` header values received from `setBy`. Following
    * RFC 6265, a cookie whose `Domain` attribute does not domain-match `setBy` is rejected (to prevent a host setting
    * cookies for unrelated domains). A `Domain` attribute which is a public suffix (see [[withPublicSuffixes]]), or one
    * set by an IP address host, is accepted only if it equals the host, and such a cookie is sent only to that host (an
    * IPv6 host can't set a `Domain`, so its cookies are host-only). A cookie with `Max-Age` <= 0 removes a matching
    * stored cookie.
    */
  def setFromSetCookieHeaders(setBy: Uri, setCookieHeaders: Iterable[String]): CookieStorage = {
    val host = hostOf(setBy)
    val updated = setCookieHeaders.flatMap(parseSetCookie).foldLeft(entries) { (acc, c) =>
      val domain = c.domain.map(normalizeDomain).getOrElse(host)
      lazy val publicSuffix = treatedAsPublicSuffix(domain, isPublicSuffix)
      val rejected = domain.isEmpty || !domainMatches(host, domain) ||
        // public suffixes are accepted only for the host itself (RFC 6265, 5.3 step 5)
        (domain != host && publicSuffix)
      if (rejected) acc
      else {
        val hostOnly = c.domain.isEmpty || publicSuffix
        val key = Key(c.name, domain, c.path.getOrElse(defaultPathOf(setBy)))
        if (c.removed) acc - key
        else acc.updated(key, Stored(c.value, c.secure, hostOnly))
      }
    }
    new CookieStorage(updated, isPublicSuffix)
  }

  /** The cookies, as `name -> value` pairs, that should be sent with a request to `uri`, according to domain-matching,
    * path-matching and the `Secure` attribute (secure cookies are only sent over `https`).
    */
  def cookiesFor(uri: Uri): Seq[(String, String)] = {
    val host = hostOf(uri)
    val path = pathOf(uri)
    val secure = uri.scheme.exists(_.equalsIgnoreCase("https"))
    entries.collect { case (key, stored) if matches(key, stored, host, path, secure) => key.name -> stored.value }.toSeq
  }

  private def matches(key: Key, stored: Stored, host: String, path: String, secure: Boolean): Boolean = {
    val domainMatch = if (stored.hostOnly) host == key.domain else domainMatches(host, key.domain)
    domainMatch && pathMatches(path, key.path) && (!stored.secure || secure)
  }

  def isEmpty: Boolean = entries.isEmpty
}

object CookieStorage {

  /** An empty storage. */
  val empty: CookieStorage = new CookieStorage(Map.empty, _ => false)

  /** The attribute key under which a [[CookieStorage]] is attached to a request; see
    * [[sttp.client4.PartialRequestBuilder.cookieStorage]].
    */
  val attributeKey: AttributeKey[CookieStorage] =
    new AttributeKey[CookieStorage]("sttp.client4.wrappers.CookieStorage")

  private val DefaultPath = "/"

  // a cookie is identified by its name, the domain it's scoped to and its path
  private case class Key(name: String, domain: String, path: String)
  private case class Stored(value: String, secure: Boolean, hostOnly: Boolean)

  // a `Set-Cookie` cookie before its domain is resolved against the setting host; `removed` marks a Max-Age <= 0
  // deletion
  private case class Parsed(
      name: String,
      value: String,
      domain: Option[String],
      path: Option[String],
      secure: Boolean,
      removed: Boolean
  )

  private def hostOf(uri: Uri): String = uri.host.map(asciiHost).getOrElse("")

  // `Uri.host` is kept as written, while requests are sent to its ASCII (IDNA) form, e.g. with Unicode dots or digits
  // mapped to ASCII ones. IPv6 addresses (containing `:`) are already ASCII, and the encoding would percent-encode them.
  // Empty if the host can't be converted.
  private def asciiHost(host: String): String =
    asciiLowerCase(if (host.contains(':')) host else Try(Uri.HostEncoding.Standard(host)).getOrElse(""))
  // independent of the default locale (with a Turkish one, `toLowerCase` maps `I` to a dotless `ı`)
  private def asciiLowerCase(s: String): String = s.map(c => if (c >= 'A' && c <= 'Z') (c + ('a' - 'A')).toChar else c)
  private def pathOf(uri: Uri): String = "/" + uri.path.mkString("/")

  // characters (as well as all up to and including space) which aren't valid in a host, but which some platforms'
  // URI serialization drops or decodes instead of failing (e.g. `example.com:8080` becomes `example.com`)
  private val InvalidDomainChars = ":/@?#%\\[]"
  // longer than any host name; also bounds the cost of converting the domain to ASCII
  private val MaxDomainLength = 255
  // "" if the domain isn't a valid host
  private def normalizeDomain(d: String): String =
    if (d.length > MaxDomainLength || d.exists(c => c <= ' ' || InvalidDomainChars.contains(c))) ""
    else asciiHost(d.stripPrefix("."))
  // a trailing dot marks a fully-qualified name: `com.` is the same domain as `com`
  private def stripTrailingDots(s: String): String = s.substring(0, s.lastIndexWhere(_ != '.') + 1)

  // RFC 6265, 5.1.4: the default-path of a cookie without a `Path` attribute is the setting request's directory - the
  // path up to, but not including, the rightmost "/" (or "/" if there is none beyond the leading one)
  private def defaultPathOf(uri: Uri): String = {
    val p = pathOf(uri)
    val lastSlash = p.lastIndexOf('/')
    if (lastSlash <= 0) DefaultPath else p.substring(0, lastSlash)
  }

  // the user's predicate, except that single-label domains always are public suffixes, and IP addresses never are (and
  // aren't passed to it)
  private def treatedAsPublicSuffix(domain: String, isPublicSuffix: String => Boolean): Boolean = {
    val d = stripTrailingDots(domain)
    !d.contains('.') || (!isIpAddress(d) && isPublicSuffix(d))
  }

  // RFC 6265, 5.1.3: equal, or `host` is a host name (not an IP address) and a subdomain of `domain`
  private def domainMatches(host: String, domain: String): Boolean =
    host == domain || (!isIpAddress(host) && host.endsWith("." + domain))

  // IPv6 addresses contain ':', which host names never do. A host ending in a numeric (decimal or hex) label is an
  // IPv4 address, possibly in a shortened form such as `127.1` (WHATWG URL "ends in a number"); no TLD is numeric.
  private def isIpAddress(host: String): Boolean = {
    val h = stripTrailingDots(host)
    val last = h.substring(h.lastIndexOf('.') + 1)
    def isHex = last.startsWith("0x") && last.drop(2).forall(c => Character.digit(c, 16) >= 0)
    host.contains(':') || last.forall(_.isDigit) || isHex
  }

  // RFC 6265, 5.1.4
  private def pathMatches(requestPath: String, cookiePath: String): Boolean =
    requestPath == cookiePath ||
      (requestPath.startsWith(cookiePath) &&
        (cookiePath.endsWith("/") || requestPath.charAt(cookiePath.length) == '/'))

  // A minimal `Set-Cookie` parser reading only the attributes used for storage. CookieWithMeta.parse isn't reused
  // because its `Expires` handling relies on java.time date formatting, which doesn't work on Scala Native; `Expires`
  // is ignored here anyway, as the storage doesn't track time-based expiry.
  private def parseSetCookie(headerValue: String): Option[Parsed] =
    headerValue.split(";").iterator.map(_.trim).filter(_.nonEmpty).toList match {
      case nameValue :: directives =>
        val eq = nameValue.indexOf('=')
        val name = if (eq < 0) nameValue else nameValue.substring(0, eq).trim
        if (name.isEmpty) None
        else {
          val value = if (eq < 0) "" else nameValue.substring(eq + 1).trim
          val attrs = directives.map { d =>
            val i = d.indexOf('=')
            if (i < 0) (d.toLowerCase, "") else (d.substring(0, i).trim.toLowerCase, d.substring(i + 1).trim)
          }.toMap
          val maxAge = attrs.get("max-age").flatMap(s => scala.util.Try(s.toLong).toOption)
          Some(
            Parsed(
              name = name,
              value = value,
              domain = attrs.get("domain").filter(_.nonEmpty),
              path = attrs.get("path").filter(_.nonEmpty),
              secure = attrs.contains("secure"),
              removed = maxAge.exists(_ <= 0)
            )
          )
        }
      case Nil => None
    }
}
