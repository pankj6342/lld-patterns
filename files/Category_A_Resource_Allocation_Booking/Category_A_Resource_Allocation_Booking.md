# Category A — Resource Allocation / Booking (Enriched)

**Analogy:** A hotel front desk — match a request to an available resource, hand over a confirmation, release it later.

**Common skeleton:** see the main Problem Bank doc. Every problem below is a variation on `Resource` + `Booking` + `AllocationStrategy` + an orchestrator.

---

## 1. Parking Lot System — Easy

**Problem Statement**
Design a multi-floor parking lot that supports different vehicle types (motorcycle, car, truck/large) and different spot sizes. When a vehicle enters, the system finds an available spot of the appropriate size, assigns it, and issues a ticket. When the vehicle exits, the system calculates a fee based on duration, frees the spot, and closes the ticket.

**Entities / Classes**
- `Vehicle` — type (enum: MOTORCYCLE, CAR, LARGE), licensePlate
- `ParkingSpot` — id, size, status (AVAILABLE/OCCUPIED), floorNumber
- `ParkingFloor` — floorNumber, list of `ParkingSpot`
- `Ticket` — id, vehicle, spot, entryTime, exitTime, fee
- `AllocationStrategy` (interface) — `findSpot(floors, vehicleType)`
- `PricingStrategy` (interface) — `calculateFee(entryTime, exitTime, spotType)`
- `ParkingLot` (orchestrator) — floors, ticketRepository, allocationStrategy, pricingStrategy

**Sample Solution (Pseudocode)**
```
class ParkingLot:
    method parkVehicle(vehicle) -> Ticket:
        spot = allocationStrategy.findSpot(floors, vehicle.type)
        if spot is null: raise NoSpotAvailable
        spot.status = OCCUPIED
        ticket = new Ticket(vehicle, spot, entryTime=now())
        ticketRepository.save(ticket)
        return ticket

    method unparkVehicle(ticketId) -> Fee:
        ticket = ticketRepository.findById(ticketId)
        ticket.exitTime = now()
        ticket.fee = pricingStrategy.calculateFee(ticket.entryTime, ticket.exitTime, ticket.spot.size)
        ticket.spot.status = AVAILABLE
        ticketRepository.save(ticket)
        return ticket.fee
```

**Common Follow-Up Questions**
- How would you support real-time display of available spots per floor?
- How would you make entry/exit thread-safe for concurrent gates? (→ see the Hard variant below)
- How would you add reserved/VIP or handicapped spots?
- How would you support different pricing tiers (flat vs. hourly vs. daily cap)?
- How would you take a spot out of service for maintenance without breaking active tickets?

---

## 2. Amazon Locker — Easy

**Problem Statement**
Design a package locker system: couriers deposit a package into an available locker of sufficient size at a given facility; the system generates a pickup code; the customer later uses the code to open the correct locker and retrieve the package. Codes/holds expire if not picked up in time.

**Entities / Classes**
- `Locker` — id, size, status (AVAILABLE/OCCUPIED), facilityId
- `Package` — id, size, recipientId
- `PickupReservation` — code, locker, package, expiryTime, status
- `LockerFacility` — id, lockers grouped by size
- `LockerService` (orchestrator) — allocationStrategy, reservationRepository

**Sample Solution (Pseudocode)**
```
class LockerService:
    method depositPackage(facility, package) -> code:
        locker = allocationStrategy.findSmallestFit(facility.lockers, package.size)
        if locker is null: raise NoLockerAvailable
        locker.status = OCCUPIED
        reservation = new PickupReservation(code=generateCode(), locker, package,
                                             expiryTime=now()+PICKUP_WINDOW)
        reservationRepository.save(reservation)
        notifyRecipient(package.recipientId, reservation.code)
        return reservation.code

    method pickup(code):
        reservation = reservationRepository.findByCode(code)
        if reservation is null or reservation.isExpired(): raise InvalidOrExpiredCode
        reservation.locker.status = AVAILABLE
        reservation.status = COMPLETED
```

**Common Follow-Up Questions**
- What happens to the package if the pickup window expires — auto return-to-sender flow?
- How would you notify the customer (tie into Category E's Notification Service)?
- How would you route a package to the nearest facility with an available locker of the right size?
- How would you handle a package that's too large for any locker at that facility?

---

## 3. Elevator System (Single Lift) — Medium

**Problem Statement**
Design a control system for a single elevator serving a building with N floors. The elevator must accept external requests (a floor button press with a direction) and internal requests (a destination floor pressed inside the car), decide the order in which to service them, and track its own state (idle, moving up, moving down, doors open).

**Entities / Classes**
- `ElevatorRequest` — floor, direction (UP/DOWN), source (EXTERNAL/INTERNAL)
- `ElevatorState` (interface: IdleState, MovingUpState, MovingDownState) — `handle(elevator)`
- `Elevator` — currentFloor, state, pendingRequests (sorted structure), capacity
- `DispatchStrategy` (interface) — decides next stop, e.g. SCAN algorithm

**Sample Solution (Pseudocode)**
```
class Elevator:
    method addRequest(request):
        pendingRequests.add(request)
        if state == IDLE: state.handle(this)   // start moving toward nearest request

    method step():                              // called each "tick"
        nextStop = dispatchStrategy.nextStop(currentFloor, direction, pendingRequests)
        if nextStop == currentFloor:
            openDoors(); pendingRequests.removeStopsAt(currentFloor)
        else:
            moveToward(nextStop)

class ScanDispatchStrategy implements DispatchStrategy:
    method nextStop(currentFloor, direction, requests):
        // continue in current direction until no more requests that way, then reverse
        candidates = requests.inDirection(direction, from=currentFloor)
        return candidates.nearest() or requests.reverseDirectionNearest()
```

**Common Follow-Up Questions**
- How would you optimize for average wait time vs. energy usage (fewer direction reversals)?
- How would you handle an emergency stop or a floor becoming temporarily inaccessible?
- What happens when the elevator is at capacity and a new stop is requested?
- How would you extend this design to support multiple elevators without a rewrite? (→ Hard variant below)

---

## 4. Meeting Room Reservation System — Medium

**Problem Statement**
Design a system for booking meeting rooms across floors/buildings. Users check a room's availability for a time window, book it (the system must reject overlapping bookings), cancel a booking, and optionally support recurring bookings (e.g., every Monday 10-11am).

**Entities / Classes**
- `Room` — id, capacity, location, status (AVAILABLE/MAINTENANCE)
- `Booking` — id, room, organizer, startTime, endTime, attendees, status
- `RecurrenceRule` — frequency, endDate (for recurring bookings)
- `BookingService` (orchestrator) — bookingRepository, conflict checker

**Sample Solution (Pseudocode)**
```
class BookingService:
    method isAvailable(room, start, end) -> boolean:
        existing = bookingRepository.findByRoom(room, statusIn=[ACTIVE])
        return existing.none(b -> overlaps(b.startTime, b.endTime, start, end))

    method bookRoom(room, organizer, start, end) -> Booking:
        if not isAvailable(room, start, end): raise RoomConflict
        booking = new Booking(room, organizer, start, end, status=ACTIVE)
        bookingRepository.save(booking)
        notifyAttendees(booking)          // Observer
        return booking

    method overlaps(existingStart, existingEnd, newStart, newEnd) -> boolean:
        return newStart < existingEnd and existingStart < newEnd
```

**Common Follow-Up Questions**
- How would you efficiently support recurring bookings without generating infinite future rows?
- How would you handle two simultaneous booking requests for the same slot (race condition)?
- How would you suggest alternative rooms/times when the requested slot is taken?
- How would you notify attendees of a change or cancellation?

---

## 5. Movie Ticket Booking System (BookMyShow-style) — Medium

**Problem Statement**
Design a movie ticket booking system: users browse movies and shows across theaters, view a seat layout for a specific show, select seats, and complete payment. The system must never let two users book the same seat, and should temporarily "hold" selected seats so they aren't grabbed by someone else while the user is paying.

**Entities / Classes**
- `Movie`, `Theater`, `Screen`, `Show` (movie + screen + startTime)
- `Seat` — id, type (REGULAR/PREMIUM), status
- `SeatHold` — show, seatIds, userId, expiryTime
- `Booking` — show, seats, user, payment status
- `BookingService` (orchestrator)

**Sample Solution (Pseudocode)**
```
class BookingService:
    method holdSeats(show, seatIds, userId) -> SeatHold:
        for seatId in seatIds:
            seat = show.getSeat(seatId)
            if seat.status != AVAILABLE: raise SeatUnavailable
            seat.status = HELD                       // atomic per-seat check-and-set
        hold = new SeatHold(show, seatIds, userId, expiryTime=now()+HOLD_WINDOW)
        holdRepository.save(hold)
        return hold

    method confirmBooking(holdId, payment):
        hold = holdRepository.findById(holdId)
        if hold.isExpired(): raise HoldExpired
        if not paymentGateway.charge(payment): raise PaymentFailed
        booking = new Booking(hold.show, hold.seatIds, hold.userId, status=CONFIRMED)
        for seatId in hold.seatIds: hold.show.getSeat(seatId).status = BOOKED
        return booking

    // background job: on hold expiry, release seats back to AVAILABLE
```

**Common Follow-Up Questions**
- How would you prevent double-booking under a "thundering herd" for a popular show's release?
- What happens to held seats if payment fails or the hold times out?
- How would you support dynamic/surge pricing for high-demand shows?
- How would you keep the seat-map UI in sync in near real-time across many users viewing the same show?

---

## 6. Car Rental System — Medium

**Problem Statement**
Design a car rental system: customers search available vehicles by category, location, and date range, make a reservation, check out and later return the vehicle, and get charged based on rental duration, vehicle category, and optional add-ons (insurance, GPS). Prevent overlapping reservations for the same vehicle and support late-return penalties.

**Entities / Classes**
- `Vehicle` — category, status, location
- `Reservation` — vehicle, customer, startDate, endDate, status
- `PricingStrategy` (interface) — base rate + `AddOnDecorator`s (insurance, GPS)
- `RentalAgreement` — reservation, actualReturnDate, finalCharge

**Sample Solution (Pseudocode)**
```
class RentalService:
    method reserveVehicle(customer, category, location, start, end) -> Reservation:
        vehicle = findAvailableVehicle(category, location, start, end)   // interval-overlap check, like Category A's Meeting Room
        if vehicle is null: raise NoVehicleAvailable
        reservation = new Reservation(vehicle, customer, start, end, status=CONFIRMED)
        reservationRepository.save(reservation)
        return reservation

    method returnVehicle(reservation, actualReturnDate) -> finalCharge:
        baseCharge = pricingStrategy.calculate(reservation.startDate, actualReturnDate, reservation.vehicle.category)
        if actualReturnDate > reservation.endDate:
            baseCharge += lateFeePolicy.calculate(actualReturnDate - reservation.endDate)
        reservation.status = CLOSED
        return baseCharge
```

**Common Follow-Up Questions**
- How would you support one-way rentals (pick up at location A, return at location B)?
- How would you layer add-ons (insurance, GPS) onto the base price cleanly? (Decorator)
- How would you support loyalty tiers or corporate account discounts?
- How would you block a vehicle's availability for scheduled maintenance?

---

## 7. Hotel Management System — Medium

**Problem Statement**
Design a hotel management system: room types (single, double, suite), searching availability for a date range, booking, check-in/check-out, housekeeping status tracking, and generating a bill covering room charges plus incidental services. Prevent double-booking the same room for overlapping dates.

**Entities / Classes**
- `Room` — type, status (AVAILABLE/OCCUPIED/CLEANING/MAINTENANCE)
- `Reservation` — room, guest, checkInDate, checkOutDate, status
- `Guest`, `Invoice` — line items (room charge + services)
- `HotelService` (orchestrator)

**Sample Solution (Pseudocode)**
```
class HotelService:
    method searchAvailability(roomType, checkIn, checkOut) -> List<Room>:
        return rooms.filter(r -> r.type == roomType and not hasOverlappingReservation(r, checkIn, checkOut))

    method bookRoom(guest, room, checkIn, checkOut) -> Reservation:
        reservation = new Reservation(room, guest, checkIn, checkOut, status=CONFIRMED)
        reservationRepository.save(reservation)
        return reservation

    method checkIn(reservation): room.status = OCCUPIED; reservation.status = ACTIVE
    method checkOut(reservation) -> Invoice:
        room.status = CLEANING
        reservation.status = CLOSED
        return billingService.generateInvoice(reservation)
```

**Common Follow-Up Questions**
- How would you model overbooking strategies that real hotels intentionally use?
- How would you support a mid-stay room upgrade or transfer?
- How would you tie housekeeping completion status into a room becoming bookable again?
- How would you support group bookings (multiple rooms under one reservation)?

---

## 8. Elevator System — Multiple Lifts — Hard

**Problem Statement**
Extend the single-elevator design to N elevators serving one building. A central dispatcher receives each incoming request and decides which elevator should service it, aiming to balance wait time and utilization. Support at least one assignment strategy (e.g., nearest-elevator) and note how others (zone-based, least-loaded) would plug in.

**Entities / Classes**
- `Elevator` — same single-elevator state machine as before, now one of many
- `Building` — floors, list of elevators
- `DispatchStrategy` (interface) — `selectElevator(elevators, request)`
- `ElevatorDispatcher` (orchestrator)

**Sample Solution (Pseudocode)**
```
class ElevatorDispatcher:
    method requestElevator(floor, direction):
        elevator = dispatchStrategy.selectElevator(elevators, Request(floor, direction))
        elevator.addRequest(Request(floor, direction))

class NearestElevatorStrategy implements DispatchStrategy:
    method selectElevator(elevators, request):
        candidates = elevators.filter(e -> e.isMovingTowardOrIdleAt(request.floor))
        return candidates.minBy(e -> abs(e.currentFloor - request.floor)) or elevators.minBy(e -> abs(e.currentFloor - request.floor))
```
Each `Elevator` continues to run its own independent state machine (from problem #3) — the dispatcher only decides *which* elevator gets a request, not how that elevator services its queue.

**Common Follow-Up Questions**
- How would you rebalance idle elevators toward likely future demand (e.g., ground floor at 9am)?
- How would "nearest elevator" cause starvation for a far-away request, and how would you fix it?
- How would you handle an elevator going out of service mid-operation (reassign its pending requests)?
- How would you add priority overrides (VIP floor, fire alarm recall to ground floor)?

---

## 9. Parking Lot — Multithreaded — Hard

**Problem Statement**
Take the Parking Lot design (problem #1) and make it correct under concurrent access — multiple gates allowing cars in and out simultaneously — without double-allocating a spot, losing an update, or deadlocking.

**Entities / Classes**
Same as problem #1, plus: a locking strategy (per-spot lock, not a single lot-wide lock) and a fairness mechanism (queue).

**Sample Solution (Pseudocode)**
```
class ParkingSpot:
    lock: Mutex
    status: AVAILABLE | OCCUPIED

class ParkingLot:
    method parkVehicle(vehicle) -> Ticket:
        candidateSpots = allocationStrategy.candidateSpots(floors, vehicle.type)   // ordered list, no lock held yet
        for spot in candidateSpots:
            if spot.lock.tryAcquire():
                try:
                    if spot.status == AVAILABLE:
                        spot.status = OCCUPIED
                        return issueTicket(vehicle, spot)
                finally:
                    spot.lock.release()
        raise NoSpotAvailable   // or enqueue the request for a fair FCFS retry
```
Key design decision: **lock at the individual spot level, never at the floor or lot level** — this avoids one slow operation blocking unrelated spots, and avoids the classic deadlock where thread A holds a floor lock waiting for a spot lock that thread B (holding that spot lock) is waiting to release after acquiring the same floor lock. Always acquire locks in a fixed order (e.g., always spot before floor, never both) to prevent circular waits.

**Common Follow-Up Questions**
- Why spot-level locking instead of lot-level or floor-level — what do you lose/gain at each granularity?
- How exactly could a deadlock arise here, and how does your lock-ordering rule prevent it?
- How would you guarantee fairness (first-come-first-served) across multiple gates under contention?
- How would this design change if the parking lot were split across multiple servers instead of one process (distributed locking)?
