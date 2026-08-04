# Category D — Data-Structure-Centric / Algorithmic (Enriched)

**Analogy:** A small desk with limited drawer space — fast lookup, plus a rule for what to remove when it's full.

**Common skeleton:** see the main Problem Bank doc — `Cache<K,V>` + pluggable `EvictionPolicy`.

---

## 1. LRU Cache — Easy

**Problem Statement**
Design a fixed-capacity cache supporting `get(key)` and `put(key, value)`, both in O(1) time. When the cache is full and a new key is inserted, evict the least-recently-used entry (the one that hasn't been accessed for the longest time).

**Entities / Classes**
- `Node` — key, value, prev, next (doubly linked list node)
- `LRUCache` — capacity, `HashMap<key, Node>`, doubly linked list with `head` (most recent) and `tail` (least recent)

**Sample Solution (Pseudocode)**
```
class LRUCache:
    method get(key) -> value:
        if key not in map: return null
        node = map[key]
        moveToHead(node)
        return node.value

    method put(key, value):
        if key in map:
            node = map[key]; node.value = value; moveToHead(node); return
        if map.size >= capacity:
            evicted = removeTail()
            map.remove(evicted.key)
        node = new Node(key, value)
        addToHead(node)
        map[key] = node

    method moveToHead(node): removeFromList(node); addToHead(node)
```
The combination is the key insight: `HashMap` gives O(1) key lookup; the doubly linked list gives O(1) removal/reinsertion, which an array or singly-linked list cannot.

**Common Follow-Up Questions**
- How would you make `get`/`put` thread-safe under concurrent access without serializing everything through one giant lock?
- How would you add TTL-based expiry on top of LRU?
- How would you shard this cache across multiple nodes for horizontal scale?
- How would you expose hit-rate / eviction-count statistics without slowing down the hot path?

---

## 2. Rate Limiter — Medium

**Problem Statement**
Design a rate limiter that decides whether to allow or deny a request from a given client, based on a configurable limit (e.g., 100 requests/minute). Support at least two algorithms — e.g., Token Bucket and Sliding Window — behind the same interface, chosen via configuration.

**Entities / Classes**
- `RateLimiter` (interface) — `allowRequest(clientId)`
- `TokenBucketLimiter`, `SlidingWindowLimiter`, `FixedWindowLimiter` (concrete strategies)
- `RateLimiterFactory` — builds the configured limiter per client/API

**Sample Solution (Pseudocode)**
```
class TokenBucketLimiter implements RateLimiter:
    capacity, refillRatePerSecond
    tokens: Map<clientId, {count, lastRefillTime}>

    method allowRequest(clientId):
        bucket = tokens.getOrCreate(clientId, {count: capacity, lastRefillTime: now()})
        elapsed = now() - bucket.lastRefillTime
        bucket.count = min(capacity, bucket.count + elapsed * refillRatePerSecond)
        bucket.lastRefillTime = now()
        if bucket.count >= 1:
            bucket.count -= 1
            return true
        return false

class SlidingWindowLimiter implements RateLimiter:
    windowSizeSeconds, maxRequests
    requestLog: Map<clientId, List<timestamp>>

    method allowRequest(clientId):
        log = requestLog.getOrCreate(clientId, [])
        log.removeAll(t -> t < now() - windowSizeSeconds)
        if log.size < maxRequests:
            log.add(now()); return true
        return false
```

**Common Follow-Up Questions**
- How would you support different limits per API endpoint or per user subscription tier?
- How would you make this work across multiple servers sharing one limit (distributed rate limiting)?
- What are the trade-offs between Token Bucket (bursty, memory-light), Sliding Window Log (precise, memory-heavy), and Fixed Window (efficient, but has boundary burst issues)?
- How would clock skew between servers affect a distributed sliding window, and how would you mitigate it?

---

## 3. LFU Cache — Medium

**Problem Statement**
Design a fixed-capacity cache like LRU, but the eviction rule is Least Frequently Used: on overflow, evict the entry with the lowest access count (breaking ties by least-recently-used among equally infrequent entries). Both `get` and `put` should run in O(1).

**Entities / Classes**
- `Node` — key, value, frequency
- `LFUCache` — `HashMap<key, Node>`, `HashMap<frequency, DoublyLinkedList<Node>>`, `minFrequency` tracker

**Sample Solution (Pseudocode)**
```
class LFUCache:
    method get(key) -> value:
        if key not in keyMap: return null
        node = keyMap[key]
        bumpFrequency(node)
        return node.value

    method put(key, value):
        if key in keyMap:
            keyMap[key].value = value; bumpFrequency(keyMap[key]); return
        if keyMap.size >= capacity:
            listAtMin = freqMap[minFrequency]
            evicted = listAtMin.removeTail()          // least-recently-used among min-frequency
            keyMap.remove(evicted.key)
        node = new Node(key, value, frequency=1)
        keyMap[key] = node
        freqMap[1].addToHead(node)
        minFrequency = 1

    method bumpFrequency(node):
        freqMap[node.frequency].remove(node)
        node.frequency += 1
        freqMap[node.frequency].addToHead(node)
        if freqMap[minFrequency].isEmpty(): minFrequency += 1
```

**Common Follow-Up Questions**
- How exactly does the tie-break (LRU-within-same-frequency) work, and why is a bucket-of-lists needed instead of one global structure?
- How would you add a time-decay so very old high-frequency items don't permanently dominate?
- How would you make this thread-safe?
- How would you unify LRU, LFU, and TTL behind one configurable cache? (→ Category D's Hard problem)

---

## 4. Autocomplete / Trie-Based Search — Medium

**Problem Statement**
Design a type-ahead suggestion system: given a prefix typed so far, return the top-k most relevant terms from a dictionary of terms and frequencies, and support inserting/updating terms as usage data arrives.

**Entities / Classes**
- `TrieNode` — children (map: char → TrieNode), isEndOfWord, frequency
- `Trie` — root
- `AutocompleteService` (orchestrator)

**Sample Solution (Pseudocode)**
```
class Trie:
    method insert(word, frequency):
        node = root
        for ch in word:
            node = node.children.getOrCreate(ch, new TrieNode())
        node.isEndOfWord = true
        node.frequency = frequency

    method search(prefix, k) -> List<word>:
        node = root
        for ch in prefix:
            if ch not in node.children: return []
            node = node.children[ch]
        results = []
        dfsCollectWords(node, prefix, results)     // collect all words under this node
        return results.sortByDescending(frequency).take(k)
```

**Common Follow-Up Questions**
- How would you precompute and cache the top-k words at each Trie node instead of doing a DFS on every keystroke?
- How would you add fuzzy matching to tolerate typos?
- How would you update rankings in near real-time as term popularity shifts?
- How would this scale if the dictionary has tens of millions of terms (memory footprint of a Trie)?

---

## 5. Cache Manager (Multi-Policy) — Hard

**Problem Statement**
Design a cache that supports pluggable eviction policies chosen at configuration time — LRU, LFU, or TTL-based — is thread-safe under concurrent access, supports expiration cleanup (lazy and/or eager), and exposes basic statistics (hit rate, eviction count).

**Entities / Classes**
- `EvictionPolicy` (interface) — `onAccess(key)`, `onInsert(key)`, `evictionCandidate()`
- `LRUPolicy`, `LFUPolicy`, `TTLPolicy` (concrete strategies)
- `CacheManager` — capacity, store, policy, lock, stats
- `CacheStats` — hits, misses, evictions

**Sample Solution (Pseudocode)**
```
class CacheManager<K, V>:
    store: HashMap<K, V>
    policy: EvictionPolicy         // injected — LRU, LFU, or TTL
    lock: ReadWriteLock
    stats: CacheStats

    method get(key) -> V:
        lock.readLock()
        try:
            if key not in store: stats.misses++; return null
            policy.onAccess(key)
            stats.hits++
            return store[key]
        finally: lock.readUnlock()

    method put(key, value):
        lock.writeLock()
        try:
            if store.size >= capacity and key not in store:
                evictKey = policy.evictionCandidate()
                store.remove(evictKey); stats.evictions++
            store[key] = value
            policy.onInsert(key)
        finally: lock.writeUnlock()

// TTLPolicy additionally runs a background sweeper thread that periodically
// removes keys past their expiry, independent of access patterns (eager expiry).
```

**Common Follow-Up Questions**
- How would you combine policies — e.g., LRU-among-items-with-the-same-TTL-bucket?
- Lazy expiry (check on access) vs. eager expiry (background sweeper) — what are the trade-offs, and would you use both?
- How would you avoid serializing all cache access through one global lock (read-write locks, striped locks, or sharded caches)?
- How would you expose per-key or per-policy metrics without adding meaningful latency to the hot path?
