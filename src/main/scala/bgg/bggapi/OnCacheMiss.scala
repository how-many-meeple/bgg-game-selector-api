package bgg.bggapi

/** What a GameService resolver does when the data it needs isn't cached. */
enum OnCacheMiss:
  /** Loads it from BGG within the call. */
  case FetchLive

  /** Fails with `Fail.NotCached`, for the caller to have it loaded in the background. A large history can take minutes
    * to load: far past API Gateway's 29s limit on one request.
    */
  case Defer
