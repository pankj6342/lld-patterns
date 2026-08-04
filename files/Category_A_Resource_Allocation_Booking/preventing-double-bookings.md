# Concurrency & Double Booking Handling (LLD Notes)

## Problem Statement

Prevent **double booking** of the same resource (hotel room, meeting room, rental car, etc.) when multiple users try to book overlapping date ranges concurrently.

---

# Booking Entity

```java
class Booking {

    private String bookingId;

    private String resourceId;   // Room, Car, Meeting Room

    private LocalDate checkIn;

    private LocalDate checkOut;

    private BookingStatus status;
}
```

**Assumption**

`checkOut` is **exclusive**.

Example

```
Booking

Jan 10 -------- Jan 15
```

Occupies

```
10
11
12
13
14
```

The room becomes available on **Jan 15**.

---

# Overlapping Date Ranges

Two bookings overlap if

```
requestedCheckIn < existingCheckOut

AND

existingCheckIn < requestedCheckOut
```

Implementation

```java
boolean overlaps(Booking booking,
                 LocalDate checkIn,
                 LocalDate checkOut) {

    return checkIn.isBefore(booking.getCheckOut())
        && booking.getCheckIn().isBefore(checkOut);
}
```

---

## Example 1

Existing

```
10 -------- 15
```

Request

```
13 -------- 17
```

Evaluation

```
13 < 15 ✔

10 < 17 ✔
```

Result

```
Overlap = TRUE
```

Booking should be rejected.

---

## Example 2

Existing

```
10 -------- 15
```

Request

```
15 -------- 20
```

Evaluation

```
15 < 15 ✘
```

Result

```
No overlap
```

Booking is allowed.

---

# Basic Booking Flow

```java
Booking book(resourceId,
             checkIn,
             checkOut) {

    List<Booking> bookings =
        repository.findByResource(resourceId);

    for (Booking booking : bookings) {

        if(overlaps(booking, checkIn, checkOut)) {

            throw new ResourceUnavailableException();
        }
    }

    Booking booking = new Booking(...);

    repository.save(booking);

    return booking;
}
```

Works correctly in a **single-threaded** environment.

---

# Concurrency Problem

Suppose two users try booking the same room simultaneously.

```
Thread A

Read bookings

No overlap

-------------------------

Thread B

Read bookings

No overlap

-------------------------

Thread A saves booking

-------------------------

Thread B saves booking
```

Result

```
Double Booking
```

Reason

```
Race Condition
```

---

# Solution 1 — Application-Level Lock (Pessimistic Lock)

Lock the resource before checking availability.

```java
Lock lock = roomLocks.computeIfAbsent(
        roomId,
        id -> new ReentrantLock());

lock.lock();

try {

    checkOverlap();

    saveBooking();

}
finally {

    lock.unlock();
}
```

Flow

```
Acquire Lock

↓

Check Availability

↓

Create Booking

↓

Release Lock
```

### Pros

- Easy to understand
- Good for a single application instance

### Cons

- Doesn't work across multiple servers without a distributed lock.

---

# Solution 2 — Database Row Lock

Use a transaction with row-level locking.

```sql
BEGIN;

SELECT *
FROM bookings
WHERE room_id = ?
FOR UPDATE;

-- Check overlap

INSERT INTO bookings (...);

COMMIT;
```

Flow

```
Transaction Begins

↓

Lock Booking Rows

↓

Check Overlap

↓

Insert Booking

↓

Commit
```

Other transactions wait until the lock is released.

---

# Solution 3 — Optimistic Locking

Maintain a version number.

```
Room

Version = 10
```

Two users read Version 10.

Thread A updates successfully.

```
Version = 11
```

Thread B tries to update Version 10.

```
Update Failed

Retry
```

Best when booking conflicts are infrequent.

---

# Solution 4 — Reservation / Hold

Common in hotels, airlines, and movie ticket systems.

Flow

```
Available

↓

Held (5 minutes)

↓

Payment

↓

Confirmed
```

If payment fails or times out

```
Held

↓

Expired

↓

Available Again
```

This prevents another user from booking while payment is in progress.

---

# Booking Status

```java
enum BookingStatus {

    HELD,

    CONFIRMED,

    CANCELLED,

    EXPIRED
}
```

Overlap checks should consider only

```
HELD

CONFIRMED
```

Ignore

```
CANCELLED

EXPIRED
```

---

# Database Schema

## Resource

```
id

name
```

## Booking

```
id

resource_id

check_in

check_out

status
```

---

# Efficient Overlap Query

Instead of loading every booking

```java
findAllBookings(resourceId)
```

query only overlapping bookings.

```sql
SELECT *
FROM bookings
WHERE resource_id = :resourceId
AND status IN ('HELD','CONFIRMED')
AND check_in < :requestedCheckOut
AND check_out > :requestedCheckIn;
```

This scales much better and benefits from database indexes.

---

# Indexes

Recommended composite index

```sql
(resource_id, check_in, check_out)
```

or

```sql
(resource_id, check_in)
```

depending on the database and query patterns.

---

# Time Complexity

Naive

```
Read all bookings

O(n)
```

Indexed query

```
Database performs efficient range search

≈ O(log n)
```

---

# Interview Discussion Points

Mention:

- Date ranges
- Exclusive check-out
- Overlap detection
- Race conditions
- Transactions
- Pessimistic locking
- Optimistic locking
- Reservation/Hold state
- Database indexing
- Efficient overlap queries

---

# Key Takeaways

### Overlap Formula

```
requestedCheckIn < existingCheckOut

AND

existingCheckIn < requestedCheckOut
```

---

### Prevent Double Booking

- Lock the resource
- Check overlap
- Save booking
- Commit transaction

---

### During Payment

```
Available

↓

Held

↓

Confirmed

OR

Expired
```

---

# Interview One-Liner

> Store bookings as date ranges with an exclusive `checkOut`, detect conflicts using the standard interval overlap condition, execute the check and insert atomically inside a transaction (or under a lock), and use a temporary **HELD** state during payment to prevent double bookings while maintaining high concurrency.