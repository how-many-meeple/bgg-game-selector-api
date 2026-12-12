package bgg.domain

// Open hierarchy — modules can extend with domain-specific subtypes
abstract class Fail

object Fail:
  case class NotFound(what: String) extends Fail
  case class Conflict(msg: String) extends Fail
  case class IncorrectInput(msg: String) extends Fail
  case class Unauthorized(msg: String) extends Fail
  case object Forbidden extends Fail
  // BGG-specific failures
  case class BggRateLimited(msg: String) extends Fail
  case class BggUserNotFound(user: String) extends Fail
  case class BggListNotFound(id: String) extends Fail
  case class PrefetchInProgress(status: String) extends Fail
  // The data isn't cached and the caller asked not to load it inline (see OnCacheMiss.Defer)
  case class NotCached(what: String) extends Fail
