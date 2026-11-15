package core.launcher

/**
 * Pure ranking of `$PATH`-scanned executables against the launcher's typed
 * text. The shell scans the directory tree; this is the part
 * that decides, given that list, what the best-match completion is.
 */
object PathSearch:

  /**
   * Order `candidates` by how well each matches `query`: exact, then
   * prefix, then substring, then subsequence (`query`'s characters appear
   * in order, not necessarily contiguous); ties within a tier broken
   * lexicographically. Candidates matching none of these tiers are
   * dropped. An empty query ranks nothing — no completion with no typed
   * text.
   */
  def rank(candidates: Vector[String], query: String): Vector[String] =
    if query.isEmpty then Vector.empty
    else
      candidates
        .map(c => (c, tier(c, query)))
        .filter((_, t) => t >= 0)
        .sortBy((c, t) => (t, c))
        .map((c, _) => c)

  private def tier(candidate: String, query: String): Int =
    if candidate == query then 0
    else if candidate.startsWith(query) then 1
    else if candidate.contains(query) then 2
    else if isSubsequence(candidate, query) then 3
    else -1

  /** Whether every character of `query` occurs in `s`, in order. */
  private def isSubsequence(s: String, query: String): Boolean =
    var si = 0
    var qi = 0
    while si < s.length && qi < query.length do
      if s(si) == query(qi) then qi += 1
      si += 1
    qi == query.length
