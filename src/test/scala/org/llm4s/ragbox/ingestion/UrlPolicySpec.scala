package org.llm4s.ragbox.ingestion

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.prop.TableDrivenPropertyChecks

import java.net.{InetAddress, UnknownHostException}

class UrlPolicySpec extends AnyFlatSpec with Matchers with TableDrivenPropertyChecks {

  /** A resolver that never touches the network. */
  private val fakeDns: Map[String, Seq[String]] = Map(
    "public.example" -> Seq("93.184.215.14"),
    "docs.example.com" -> Seq("93.184.215.14"),
    "intranet.example" -> Seq("10.1.2.3"),
    "mixed.example" -> Seq("93.184.215.14", "192.168.1.10"),
    "metadata.example" -> Seq("169.254.169.254")
  )

  private def resolve(host: String): Seq[InetAddress] =
    fakeDns.get(host).map(_.map(InetAddress.getByName)).getOrElse(throw new UnknownHostException(host))

  private def policy(config: UrlPolicyConfig = UrlPolicyConfig()) = new UrlPolicy(config, resolve)

  private val blocked = Table(
    "url",
    // loopback, in every spelling
    "http://127.0.0.1/",
    "http://127.1/",
    "http://2130706433/",
    "http://0x7f.1/",
    "http://0x7f000001/",
    "http://0177.0.0.1/",
    "http://017700000001/",
    "http://[::1]/",
    "http://[::ffff:127.0.0.1]/",
    "http://[::ffff:7f00:1]/",
    "http://localhost/",
    "http://LOCALHOST./",
    "http://foo.localhost/",
    // cloud metadata and link-local
    "http://169.254.169.254/latest/meta-data/",
    "http://[fd00:ec2::254]/",
    "http://[fe80::1]/",
    "http://[::ffff:169.254.169.254]/",
    "http://metadata.google.internal/",
    "http://metadata.example/",
    // private
    "http://10.0.0.1/",
    "http://172.16.5.4/",
    "http://192.168.0.1/",
    "http://[fc00::1]/",
    "http://intranet.example/",
    "http://mixed.example/",
    // unspecified, multicast, CGNAT
    "http://0.0.0.0/",
    "http://0/",
    "http://[::]/",
    "http://224.0.0.1/",
    "http://[ff02::1]/",
    "http://100.64.0.1/",
    "http://100.127.255.254/"
  )

  "UrlPolicy" should "refuse non-public addresses in any form" in {
    forAll(blocked) { url =>
      withClue(url) { policy().check(url).isLeft shouldBe true }
    }
  }

  it should "allow public hosts and addresses" in {
    Seq(
      "https://public.example/page",
      "http://93.184.215.14/",
      "https://docs.example.com:8443/a?b=c",
      "http://100.128.0.1/",
      "http://[2606:2800:220:1:248:1893:25c8:1946]/"
    ).foreach { url =>
      withClue(url) { policy().check(url).isRight shouldBe true }
    }
  }

  it should "only allow http and https" in {
    Seq("file:///etc/passwd", "ftp://public.example/", "jar:http://public.example/x.jar!/", "gopher://public.example/", "public.example")
      .foreach { url =>
        withClue(url) { policy().check(url) shouldBe Left("Only http and https URLs are allowed") }
      }
  }

  it should "refuse embedded credentials, unresolvable hosts and malformed URLs" in {
    policy().check("http://user:pw@public.example/") shouldBe Left("URLs with embedded credentials are not allowed")
    policy().check("http://nowhere.example/") shouldBe Left("URL host could not be resolved")
    policy().check("http://").isLeft shouldBe true
    policy().check("http://[::1/").isLeft shouldBe true
    policy().check("").isLeft shouldBe true
  }

  it should "mask the login, query values and fragment in a URL to display, and only those" in {
    Seq(
      "https://me:s3cret@docs.example.com/a?b=c" -> "https://****@docs.example.com/a?b=****",
      "https://s3cret@docs.example.com/" -> "https://****@docs.example.com/",
      // Unencoded special characters in the password
      "https://me:s3/c re@t@docs.example.com/" -> "https://****@docs.example.com/",
      "https://me:12/s3 cret@docs.example.com/" -> "https://****@docs.example.com/",
      // Not a URL the policy could accept
      "me:s3/cret@docs.example.com/" -> "****@docs.example.com/",
      "https:me:s3cret@docs.example.com/" -> "****@docs.example.com/",
      // No login
      "https://docs.example.com:8443/a" -> "https://docs.example.com:8443/a",
      "https://docs.example.com/@me/a?mail=me@example.com" -> "https://docs.example.com/@me/a?mail=****",
      "https://docs.example.com?mail=me:x@example.com" -> "https://docs.example.com?mail=****",
      // The end of a password or of a query value
      "HTTP://me:s3/c?r#e@t@docs.example.com/" -> "HTTP://****",
      "https://docs.example.com:8443/a?mail=me@s3cret&token=s3cret" -> "https://****",
      // Query values: repeated, encoded, with a separator in them, empty
      "https://docs.example.com/a?token=s3cret&v=1&token=s3cret" -> "https://docs.example.com/a?token=****&v=****&token=****",
      "https://docs.example.com/a?to%6Ben=s3%26cret%3D&next=https://x.example/?t=s3cret" ->
        "https://docs.example.com/a?to%6Ben=****&next=****",
      "https://docs.example.com/a?sig=czNjcmV0==&&empty=" -> "https://docs.example.com/a?sig=****&&****",
      // Without a name there is nothing to show
      "https://docs.example.com/a?s3cret" -> "https://docs.example.com/a?****",
      "https://docs.example.com/a?czNjcmV0==&=s3cret&token%3Ds3cret" -> "https://docs.example.com/a?****&****&****",
      "https://docs.example.com/a?s3cret?v=1" -> "https://docs.example.com/a?****",
      "https://docs.example.com/a?" -> "https://docs.example.com/a?",
      // The fragment, which can be the rest of an unencoded value
      "https://docs.example.com/a?token=s3#cret&v=s3cret" -> "https://docs.example.com/a?token=****#****",
      "https://docs.example.com/a#/b?token=s3cret" -> "https://docs.example.com/a#****",
      // Malformed
      "https://docs.example.com/a b?token=s3 \ncret" -> "https://docs.example.com/a b?token=****",
      "docs.example.com/a?token=s3cret" -> "docs.example.com/a?token=****",
      "https://[::1/a?token=s3cret" -> "https://[::1/a?token=****",
      "" -> ""
    ).foreach { case (url, masked) => UrlPolicy.maskSecrets(url) shouldBe masked }
  }

  it should "mask what looks like a URL, a login or a password in an error, on one line" in {
    val id = "https://docs.example.com/a b?token=s3 cret"
    Seq(
      s"Cannot fetch $id: 403" -> "Cannot fetch https://docs.example.com/a b?token=**** 403",
      "GET /a?token=s3cret failed\n  at line 1" -> "GET /a?token=**** failed at line 1",
      "Moved to (https://me:s3cret@x.example/a#s3cret now" -> "Moved to (https://****@x.example/a#**** now",
      "No route to jdbc:postgresql://me:s3cret@db/kb" -> "No route to ****@db/kb",
      "Bad jdbc:postgresql://db/kb?user=me&password=s3cret" -> "Bad jdbc:postgresql://db/kb?user=****&password=****",
      "host=db password=s3cret user=me" -> "host=db password=**** user=me",
      "jdbc:sqlserver://db;password=s3cret;user=me" -> "jdbc:sqlserver://db;password=****;user=me",
      "Nothing secret, at 12:30" -> "Nothing secret, at 12:30"
    ).foreach { case (error, masked) => UrlPolicy.maskError(id, error) shouldBe masked }
    UrlPolicy.maskError("kb:7", "x" * 1000) should have length 500
  }

  it should "restrict to the allowed hosts when configured" in {
    val p = policy(UrlPolicyConfig(allowedHosts = Seq("public.example", "*.example.com")))
    p.check("https://public.example/").isRight shouldBe true
    p.check("https://docs.example.com/").isRight shouldBe true
    p.check("https://example.com.evil.example/").isLeft shouldBe true
    p.check("https://93.184.215.14/") shouldBe
      Left("Host is not in the allowed hosts list (ingestion.url.allowed-hosts)")
    // An allowed host is still subject to the address check
    policy(UrlPolicyConfig(allowedHosts = Seq("intranet.example"))).check("http://intranet.example/").isLeft shouldBe true
  }

  it should "skip the address check only when private networks are explicitly allowed" in {
    val p = policy(UrlPolicyConfig(allowPrivateNetworks = true))
    p.check("http://intranet.example/").isRight shouldBe true
    p.check("http://10.0.0.1/").isRight shouldBe true
    p.check("file:///etc/passwd").isLeft shouldBe true
  }

  it should "be the llm4s UrlPolicy the loaders enforce, returning the addresses to connect to" in {
    val p: org.llm4s.rag.loader.UrlPolicy = policy(UrlPolicyConfig(allowedHosts = Seq("public.example")))
    p.resolve(new java.net.URI("https://public.example/page")).map(_.map(_.getHostAddress)) shouldBe Right(Seq("93.184.215.14"))

    // A refusal is marked as one, so a crawl skips the page; a host that does not resolve is a failed read
    val refusedPage = p.resolve(new java.net.URI("https://docs.example.com/"))
    refusedPage.left.map(_.endpoint) shouldBe Left(UrlPolicy.RefusedEndpoint)
    val privatePage = policy().resolve(new java.net.URI("http://intranet.example/"))
    privatePage.left.map(_.endpoint) shouldBe Left(UrlPolicy.RefusedEndpoint)
    // The address it resolved to stays out of the reason returned to the caller
    privatePage.left.map(_.message).left.getOrElse("") should not include "10.1.2.3"
    policy().resolve(new java.net.URI("http://nowhere.example/")).left.map(_.endpoint) shouldBe Left("nowhere.example")

    def failure(error: org.llm4s.error.NetworkError) = org.llm4s.rag.loader.LoadResult.failure("u", error)
    UrlPolicy.refused(failure(refusedPage.left.toOption.get)) shouldBe true
    UrlPolicy.refused(failure(policy().resolve(new java.net.URI("http://nowhere.example/")).left.toOption.get)) shouldBe false
  }

  it should "still refuse cloud metadata addresses when private networks are allowed" in {
    val p = policy(UrlPolicyConfig(allowPrivateNetworks = true))
    p.check("http://169.254.169.254/latest/meta-data/").isLeft shouldBe true
    p.check("http://metadata.example/").isLeft shouldBe true
  }

  "SecretQueryParams" should "leave out the named parameters and keep the rest as written" in {
    val params = SecretQueryParams(Seq("token", "Sig", "k%5b]"))
    val site = "https://Docs.example.com:443/a%20b/"
    Seq(
      "" -> "",
      "?" -> "?",
      "?lang=en&&v=%7e+1;x#top" -> "?lang=en&&v=%7e+1;x#top",
      "?token=s3cret" -> "",
      "?token" -> "",
      "?token=s3cret#top" -> "#top",
      "?token=s3cret&lang=en&v=1" -> "?lang=en&v=1",
      "?lang=en&token=s3cret&v=1" -> "?lang=en&v=1",
      "?lang=en&token=s3cret" -> "?lang=en",
      // Any case, percent-encoded, repeated
      "?TOKEN=s3cret&a=1&t%6Fken=s3cret&sig=s3cret&%53IG=s3cret&k%5B%5D=s3cret&k[]=s3cret" -> "?a=1",
      // Only whole names
      "?tokens=1&mytoken=2&token.x=3" -> "?tokens=1&mytoken=2&token.x=3",
      // Other separators, in front of the name or inside the value
      "?a=1;token=s3cret&b=2" -> "?a=1&b=2",
      "?a=1?token=s3cret&b=2" -> "?a=1&b=2",
      "?token=s3;cret?s3cret&b=2" -> "?b=2",
      "?a=1&amp;token=s3cret" -> "?a=1&amp",
      "#/page?token=s3cret&b=2" -> "#/page?b=2",
      "?a=1#token=s3cret&b=2" -> "?a=1#b=2",
      // Inside the encoded value of another parameter
      "?next=https%3A%2F%2Fx.example%2F%3Ftoken%3Ds3cret&b=2" -> "?b=2",
      "?next=%252Fp%253Fa%253D1%2526token%253Ds3cret&b=2" -> "?b=2",
      "?next=%2Fp%3Fa%3D1&b=2" -> "?next=%2Fp%3Fa%3D1&b=2",
      // Not valid encoding
      "?a=100%&token=s3%cret" -> "?a=100%"
    ).foreach { case (url, stripped) =>
      params.strip(site + url) shouldBe site + stripped
      // Or a document would be indexed again on every run
      params.strip(site + stripped) shouldBe site + stripped
      SecretQueryParams(Seq.empty).strip(site + url) shouldBe site + url
    }
  }

  it should "not take long over text a crawled page chose" in {
    val params = SecretQueryParams(Seq("token"))
    val nested = "?a=%" + "25" * 100000
    params.strip(nested) shouldBe ""
    params.strip("?" + "&token&b" * 100000).length shouldBe 200001
  }
}
