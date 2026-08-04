# Category H — Infra Utility (Enriched)

**Analogy:** A theater coat-check counter — hand over something long/bulky, get back a short unique ticket, and reliably resolve the ticket back to the original later.

**Common skeleton:** see the main Problem Bank doc — `IdGenerationStrategy` + `Repository` (or a `Composite` tree for file-system-style problems).

---

## 1. URL Shortener — Medium

**Problem Statement**
Design a service that takes a long URL and returns a short, unique alias; visiting the short alias redirects to the original URL. Support optional custom aliases and link expiry.

**Entities / Classes**
- `UrlMapping` — shortCode, longUrl, createdAt, expiresAt
- `IdGenerationStrategy` (interface) — `Base62CounterGenerator`, `HashTruncateGenerator`, `UUIDGenerator`
- `UrlRepository` — key-value store of shortCode → mapping
- `UrlShortenerService` (orchestrator)

**Sample Solution (Pseudocode)**
```
class UrlShortenerService:
    method shorten(longUrl, customAlias=None, ttl=None) -> shortCode:
        if customAlias != None:
            if urlRepository.exists(customAlias): raise AliasAlreadyTaken
            code = customAlias
        else:
            code = idGenerator.generate(longUrl)
            while urlRepository.exists(code):          // collision handling
                code = idGenerator.generate(longUrl)
        mapping = new UrlMapping(code, longUrl, createdAt=now(), expiresAt=ttl and now()+ttl)
        urlRepository.save(code, mapping)
        return code

    method resolve(shortCode) -> longUrl:
        mapping = urlRepository.findById(shortCode)
        if mapping is null or mapping.isExpired(): raise NotFoundOrExpired
        return mapping.longUrl
```
`Base62CounterGenerator` (an incrementing counter converted to base62) guarantees no collisions and short codes, at the cost of being predictable/guessable. `HashTruncateGenerator` (MD5/SHA + truncate) is less predictable but needs collision handling, as shown above.

**Common Follow-Up Questions**
- How would you handle a hash collision between two different long URLs mapping to the same short code?
- How would you clean up expired mappings — lazy check on resolve, or a background sweep?
- How would you add click analytics without slowing down the redirect path (async event, not inline)?
- How would you prevent someone from mass-scraping/guessing all short codes (rate limiting, non-sequential IDs)?

---

## 2. File System (In-Memory Directory Tree) — Medium

**Problem Statement**
Design an in-memory hierarchical file system supporting: creating a file or directory at a path, writing/reading file content, listing a directory's contents, and deleting a file or directory (recursively, if it's a non-empty directory).

**Entities / Classes**
- `Node` (abstract) — name, parent
- `File` extends `Node` — content, size
- `Directory` extends `Node` — children (map: name → `Node`)
- `FileSystem` (orchestrator) — root `Directory`

**Sample Solution (Pseudocode)**
```
abstract class Node:
    name, parent

class File extends Node:
    content: String

class Directory extends Node:
    children: Map<name, Node> = {}

class FileSystem:
    root: Directory

    method resolve(path) -> Node:                 // e.g., "/a/b/c"
        current = root
        for segment in path.split("/"):
            if segment not in current.children: raise PathNotFound
            current = current.children[segment]
        return current

    method mkdir(path):
        parent = resolve(parentPathOf(path))
        parent.children[nameOf(path)] = new Directory(nameOf(path), parent)

    method createFile(path, content):
        parent = resolve(parentPathOf(path))
        parent.children[nameOf(path)] = new File(nameOf(path), parent, content)

    method delete(path):
        node = resolve(path)
        if node is Directory and node.children.notEmpty(): deleteRecursively(node)
        node.parent.children.remove(node.name)
```

**Common Follow-Up Questions**
- How would you support symbolic links while avoiding cycles during traversal?
- How would you make repeated path lookups faster (e.g., caching resolved paths, or storing absolute references)?
- How would you add file permissions/ownership checks to `resolve`?
- How would you implement an atomic move/rename that can't leave the tree in a half-updated state?

---

## 3. Distributed Lock (LLD-Scale Version) — Hard

**Problem Statement**
Design a lock service abstraction: a client can acquire a named lock with a TTL, only one client may hold a given lock at a time, the lock auto-expires if the holder crashes without releasing it, and only the current holder can release it (no one else can accidentally release someone else's lock).

**Entities / Classes**
- `LockEntry` — name, ownerToken, expiryTime
- `LockStore` (interface) — `InMemoryLockStore` for this exercise, swappable for a real distributed store (e.g., Redis) in production
- `LockService` (orchestrator)

**Sample Solution (Pseudocode)**
```
class LockService:
    store: LockStore

    method acquire(lockName, ttl) -> ownerToken or null:
        existing = store.get(lockName)
        if existing != null and not existing.isExpired():
            return null                                  // already held
        token = generateUniqueToken()
        store.set(lockName, new LockEntry(lockName, token, expiresAt=now()+ttl))
        return token

    method release(lockName, ownerToken):
        existing = store.get(lockName)
        if existing == null or existing.ownerToken != ownerToken:
            raise NotYourLock                              // critical: prevents releasing someone else's lock
        store.delete(lockName)

    method renew(lockName, ownerToken, ttl):
        existing = store.get(lockName)
        if existing == null or existing.ownerToken != ownerToken: raise NotYourLock
        existing.expiresAt = now() + ttl
```
The `ownerToken` check on release is the crux of this problem: without it, a client whose TTL already expired could still incorrectly release a lock that a different client has since legitimately acquired.

**Common Follow-Up Questions**
- Walk through exactly how the owner-token check prevents a client from releasing a lock it no longer legitimately owns.
- How would you support a "heartbeat"/renewal mechanism for a long-running critical section that might outlive the original TTL?
- How would you extend this from an in-memory abstraction into something that actually works across multiple machines (e.g., a Redis-based or Redlock-style approach)?
- How would clock drift between the lock service and clients affect correctness, and how would you mitigate it?
