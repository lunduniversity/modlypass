import language.experimental.safe

/** Pure rules for who may connect as a worker (PRD: Feature workerKeys; PROTOCOL.md, Transport).
  * Compiled in safe mode. The key itself is checked against the key store by the gateway.
  *
  * Order of checks: where the connection really comes from (behind the trusted reverse proxy, the
  * address the proxy forwards), whether that address is allowed, whether the connection is
  * encrypted (or plain HTTP is allowed for now), and last the key.
  */
object Access {

  /** An IPv4 network such as 192.0.2.0/24. */
  case class Net(address: Long, prefixLength: Int)

  def ipv4(s: String): Option[Long] =
    s.trim.split('.').toList match
      case parts @ List(_, _, _, _) =>
        val nums = parts.map(p => if p.nonEmpty && p.length <= 3 && p.forall(_.isDigit) then p.toInt else -1)
        if nums.forall(n => n >= 0 && n <= 255) then Some(nums.foldLeft(0L)((acc, n) => acc * 256 + n)) else None
      case _ => None

  def parseNet(s: String): Either[String, Net] =
    s.trim.split('/').toList match
      case List(addr, len) =>
        (ipv4(addr), len.toIntOption.filter(n => n >= 0 && n <= 32)) match
          case (Some(a), Some(n)) => Right(Net(a, n))
          case _ => Left(s"not an IPv4 network like 192.0.2.0/24: '$s'")
      case List(addr) => ipv4(addr).map(a => Net(a, 32)).toRight(s"not an IPv4 address or network: '$s'")
      case _ => Left(s"not an IPv4 network like 192.0.2.0/24: '$s'")

  /** Comma-separated networks, e.g. the WORKER_NETS setting. Empty means none. */
  def parseNets(s: String): Either[String, List[Net]] =
    val parts = s.split(',').toList.map(_.trim).filter(_.nonEmpty)
    parts.map(parseNet).collectFirst { case Left(m) => m }.toLeft(parts.flatMap(p => parseNet(p).toOption))

  def inNet(address: Long, net: Net): Boolean =
    val shift = 32 - net.prefixLength
    (address >> shift) == (net.address >> shift)

  def isLoopback(address: String): Boolean =
    ipv4(address).exists(a => (a >> 24) == 127L) || address == "::1" || address == "0:0:0:0:0:0:0:1"

  /** The address a connection really comes from. Only the trusted proxy's forwarded address is
    * believed, and only the last entry, which the proxy added itself; earlier entries come from
    * the client and can be anything.
    */
  def realAddress(remote: String, forwardedFor: Option[String], trustedProxy: Option[String]): String =
    if trustedProxy.contains(remote) then
      forwardedFor.flatMap(_.split(',').toList.map(_.trim).filter(_.nonEmpty).lastOption).getOrElse(remote)
    else remote

  /** Why a worker connection is refused before its key is looked at, or Right when it may go on. */
  enum Refused(val status: Int, val reason: String) {
    case Address extends Refused(403, "address not allowed")
    case Unencrypted extends Refused(403, "unencrypted connection")
  }

  def checkWorkerOrigin(
    remote: String,
    forwardedFor: Option[String],
    forwardedProto: Option[String],
    trustedProxy: Option[String],
    nets: List[Net],
    plainAllowed: Boolean
  ): Either[Refused, String] =
    val viaProxy = trustedProxy.contains(remote)
    val from = realAddress(remote, forwardedFor, trustedProxy)
    val local = !viaProxy && isLoopback(remote)
    val addressOk = local || ipv4(from).exists(a => nets.exists(inNet(a, _)))
    val encrypted = viaProxy && forwardedProto.exists(_.trim.equalsIgnoreCase("https"))
    if !addressOk then Left(Refused.Address)
    else if !(local || encrypted || plainAllowed) then Left(Refused.Unencrypted)
    else Right(from)

  /** Whether an API request may go on, and whether it must carry an API key (PRD: Feature apiKeys).
    * Through the trusted reverse proxy it must have come in over HTTPS and needs a key. Straight
    * on loopback (the teacher's SSH tunnel) no key is needed. Anything else is plain HTTP from the
    * network, refused so that keys never travel unencrypted.
    */
  def checkApiOrigin(remote: String, forwardedProto: Option[String], trustedProxy: Option[String]): Either[Refused, Boolean] =
    val viaProxy = trustedProxy.contains(remote)
    if viaProxy then
      if forwardedProto.exists(_.trim.equalsIgnoreCase("https")) then Right(true) else Left(Refused.Unencrypted)
    else if isLoopback(remote) then Right(false)
    else Left(Refused.Unencrypted)

  /** The key from an Authorization header "Bearer <key>". */
  def bearer(header: Option[String]): Option[String] =
    header.map(_.trim).filter(_.startsWith("Bearer ")).map(_.drop("Bearer ".length).trim).filter(_.nonEmpty)
}
