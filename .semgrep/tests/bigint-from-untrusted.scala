// Fixture for .semgrep/rules/bigint-from-untrusted.yml (spec 037). Not compiled: semgrep --test only parses it.
package fixture

object Codec:
  def caseForm(params: Option[JArray]) = params match
    // ruleid: fukuii.bigint-from-untrusted
    case Some(JArray(JInt(n) :: Nil)) => Right(MaxPeersRequest(n.toInt))
    // ok: fukuii.bigint-from-untrusted
    case Some(JArray(JInt(n) :: Nil)) if n >= 1 && n <= MaxLimit => Right(n.toInt)
    case _ => Left(InvalidParams())

  def forForm(params: Option[JArray]) = params match
    case Some(JArray(JString(file) :: first :: Nil)) =>
      for
        f <- extractQuantity(first)
      // ruleid: fukuii.bigint-from-untrusted
      yield ExportRequest(file, f.toInt)
    case Some(JArray(raw :: Nil)) =>
      for
        f <- extractQuantity(raw)
        _ <- Either.cond(f.isValidInt && f >= 0, (), InvalidParams())
      // ok: fukuii.bigint-from-untrusted
      yield ExportRequest("", f.toInt)
    case _ => Left(InvalidParams())

  def lambdaForm(x: JValue, fields: Map[String, JValue]) =
    // ruleid: fukuii.bigint-from-untrusted
    extractQuantity(x).map(n => Request(n.toInt))
    // ruleid: fukuii.bigint-from-untrusted
    fields.get("count").collect { case JInt(n) => n.toInt }
    // ok: fukuii.bigint-from-untrusted
    fields.get("count").collect { case JInt(n) if n.isValidInt => n.toInt }
    // ok: fukuii.bigint-from-untrusted
    extractQuantity(x).map(n => Request(n))
