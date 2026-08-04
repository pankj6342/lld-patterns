# Category G — Aggregation / Ranking (Enriched)

**Analogy:** A museum curator assembling an exhibit from loans across several other museums — gather, score, order, and re-arrange when something remarkable arrives late.

**Common skeleton:** see the main Problem Bank doc — `ContentSource`/data source + `RankingStrategy` + cache + orchestrator.

---

## 1. Leaderboard — Medium

**Problem Statement**
Design a leaderboard that tracks scores for potentially millions of users, supports fast score updates, and can efficiently return the top-k users or a specific user's current rank.

**Entities / Classes**
- `ScoreEntry` — userId, score
- `Leaderboard` — a sorted structure supporting order-statistics queries (e.g., a skip list or a balanced tree, not a plain sorted array which is O(n) to update)
- `RankService` (orchestrator)

**Sample Solution (Pseudocode)**
```
class Leaderboard:
    sortedStructure: OrderStatisticTree<score, userId>   // e.g., a skip list variant
    userScores: Map<userId, score>

    method updateScore(userId, newScore):
        if userId in userScores:
            sortedStructure.remove(userScores[userId], userId)
        sortedStructure.insert(newScore, userId)
        userScores[userId] = newScore

    method getTopK(k) -> List<userId>:
        return sortedStructure.topK(k)

    method getRank(userId) -> int:
        score = userScores[userId]
        return sortedStructure.countGreaterThan(score) + 1
```
The core design decision: a plain sorted array makes `updateScore` O(n); a skip-list-like or balanced-tree-like structure with order-statistics support keeps both update and rank lookup at O(log n).

**Common Follow-Up Questions**
- How would you support multiple leaderboards (daily/weekly/all-time) without recomputing each from scratch on every update?
- How exactly does the chosen structure keep rank lookup at O(log n) instead of O(n)?
- How would you break ties in score using a secondary key (e.g., earliest achieved)?
- How would you shard this across machines for millions of frequently-updating users?

---

## 2. Feed Generator — Hard

**Problem Statement**
Design a social feed system: aggregate posts from a user's connections and followed pages, rank them with something more sophisticated than pure chronological order, cache the ranked result per user, and support pagination plus incremental updates when a new high-priority post arrives.

**Entities / Classes**
- `ContentSource` (interface) — `fetch(userId) -> List<Post>` (e.g., `FriendsPostsSource`, `FollowedPagesSource`)
- `RankingStrategy` (interface) — `score(post, userId)`
- `FeedCache` — per-user cached, ranked feed
- `FeedService` (orchestrator) — Observer-based cache invalidation

**Sample Solution (Pseudocode)**
```
class FeedService:
    method getFeed(userId, page):
        if feedCache.has(userId): return paginate(feedCache.get(userId), page)
        items = sources.flatMap(source -> source.fetch(userId))
        ranked = items.sortByDescending(item -> rankingStrategy.score(item, userId))
        feedCache.put(userId, ranked)
        return paginate(ranked, page)

    method onNewPost(post):                     // Observer: fired whenever content is created
        affectedUsers = followerGraph.followersOf(post.author)
        for userId in affectedUsers:
            if rankingStrategy.score(post, userId) > feedCache.get(userId).lowestVisibleScore():
                feedCache.invalidate(userId)     // force a re-rank on next fetch, rather than pushing eagerly
```

**Common Follow-Up Questions**
- Push model (fan-out on write, precompute every follower's feed) vs. pull model (fan-out on read, compute at request time) — how would you decide, and what does each cost?
- How would you incorporate a freshness/recency decay into the ranking score over time?
- How would you handle a celebrity account with millions of followers without the fan-out cost exploding? (hybrid push/pull)
- How would you safely A/B test two different ranking strategies against each other in production?
