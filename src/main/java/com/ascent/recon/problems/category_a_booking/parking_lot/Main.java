package com.ascent.recon.problems.category_a_booking.parking_lot;


import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

enum VehicleType {
	CAR,
	BIKE
}

enum Size {
	SMALL,
	MEDIUM,
	LARGE
}

class ParkingSpot {
	int id;
	Size size;
	boolean occupied;
	int floor;
	VehicleType vehicleType;

	ParkingSpot(int id, Size size, int floor, VehicleType vehicleType){
		this.id = id;
		this.size = size;
		this.floor = floor;
		this.occupied = false;
		this.vehicleType = vehicleType;
	}

	public boolean isOccupied() {
		return occupied;
	}

	public boolean occupy(){
		if(occupied){
			return false;
		}
		this.occupied = true;
		return true;
	}

	public boolean vacate(){
		this.occupied = false;
		return true;
	}
}

enum PricingType {
	HOURLY,
	DAILY,
	WEEKLY
};

interface PricingStrategy {
	public Double calculatePrice(Duration duration);
}

class HourlyPricingStrategy implements PricingStrategy {
	@Override
	public Double calculatePrice(Duration duration){
		return duration.toHours() * 10.0d;
	}
}

class DailyPricingStrategy implements PricingStrategy {
	@Override
	public Double calculatePrice(Duration duration){
		return duration.toDays() * 100.0d;
	}
}

class WeeklyPricingStrategy implements PricingStrategy {
	@Override
	public Double calculatePrice(Duration duration){
		return  (duration.toDays()/7) * 500.0d;
	}
}

class PricingFactory {
	public static PricingStrategy getStrategy(PricingType type){
		return switch (type){
		case DAILY ->  new DailyPricingStrategy();
		case WEEKLY -> new WeeklyPricingStrategy();
		default -> new HourlyPricingStrategy();
		};
	}
}

class Ticket {
	int id;
	String vehicleNumber;
	int parkingSpotId;
	LocalDateTime createdAt;
	PricingType pricingType;
	Double amount;
	LocalDateTime endedAt;
	boolean paid;

	Ticket(int id, String vehicleNumber, int parkingSpotId, PricingType strategy){
		this.id = id;
		this.vehicleNumber = vehicleNumber;
		this.parkingSpotId = parkingSpotId;
		this.createdAt = LocalDateTime.now();
		this.pricingType = strategy;
		this.paid = false;
	}

	public Double calculatePrice(){
		LocalDateTime end = LocalDateTime.now();
		Duration duration = Duration.between(end, createdAt);
		return PricingFactory.getStrategy(pricingType).calculatePrice(duration);
	}

	public boolean closeTicket(){
		this.endedAt = LocalDateTime.now();
		this.paid = true;
		return true;
	}
}

class Vehicle {
	String licenceNumber;
	VehicleType type;
	Size size;

	public Vehicle(String licenceNumber, VehicleType type, Size size){
		this.licenceNumber = licenceNumber;
		this.type = type;
		this.size = size;
	}
}

class ParkingSpotRepository {
	List<ParkingSpot> parkingSpots; //index: floor

	ParkingSpotRepository(int floors) {
		parkingSpots = new ArrayList<>(floors);
	}

	List<ParkingSpot> findAvailableSpotsBy(VehicleType vehicleType, Size size){
		return parkingSpots.stream().filter(spot ->
			!spot.occupied
			&& spot.size == size
			&& spot.vehicleType == vehicleType
		).toList();
	}

	int addParkingSpot(int floor, VehicleType vehicleType, Size vehicleSize){
		int id = parkingSpots.size()+1;
		parkingSpots.add(new ParkingSpot(id, vehicleSize, floor, vehicleType));
		return id;
	}

	boolean vacateParking(int parkingSpotId){
		ParkingSpot spot = parkingSpots.stream().filter(parkingSpot -> parkingSpot.id == parkingSpotId).findFirst().get();
		return spot.vacate();
	}

	boolean allotParkingSpot(int spotId){
		ParkingSpot spot = parkingSpots.stream().filter(parkingSpot -> parkingSpot.id == spotId).findFirst().get();
		return spot.occupy();
	}
}

class ParkingService {
	ParkingSpotRepository repository;

	ParkingService(int floors){
		this.repository = new ParkingSpotRepository(floors);
	}

	private List<ParkingSpot> findAvailableSpotsBy(VehicleType vehicleType, Size size){
		return repository.findAvailableSpotsBy(vehicleType, size);
	};

	private boolean allotParkingSpot(int spotId){
		return repository.allotParkingSpot(spotId);
	};

	boolean vacateParking(int parkingSpotId){
		return repository.vacateParking(parkingSpotId);
	};

	int findAndAllotParking(Vehicle vehicle) throws Exception {
		List<ParkingSpot> availableSpots = findAvailableSpotsBy(vehicle.type, vehicle.size);
		if(availableSpots.isEmpty()){
			throw new Exception("No Parking spot available");
		}

		for(ParkingSpot spot: availableSpots){
			if(allotParkingSpot(spot.id)){
				return spot.id;
			}
		}

		throw new Exception("No Parking spot could be booked");
	};

	void addParkingSpot(int floor, VehicleType vehicleType, Size vehicleSize){
		repository.addParkingSpot(floor, vehicleType, vehicleSize);
	}
}

class TicketService {
	PricingType pricingType;
	List<Ticket> tickets;

	TicketService(PricingType type){
		this.pricingType = type;
		this.tickets = new ArrayList<>();
	}

	public int generateTicket(String vehicleNumber, int parkingSpotId){
		int id = tickets.size()+1;
		tickets.add(new Ticket(id, vehicleNumber, parkingSpotId, pricingType));
		return id;
	}

	public Double calculatePrice(int ticketId){
		Ticket ticket = tickets.stream().filter(t -> t.id == ticketId).findFirst().get();
		return ticket.calculatePrice();
	}

	public boolean closeTicket(int ticketId){
		Ticket ticket = tickets.stream().filter(t -> t.id == ticketId).findFirst().get();
		return ticket.closeTicket();
	}
}

//orchestrator
class BookingService {
	ParkingService parkingService;
	TicketService ticketService;

	public BookingService(ParkingService parkingService, TicketService ticketService){
		this.parkingService = parkingService;
		this.ticketService = ticketService;
	}

	public int bookParking(Vehicle vehicle) throws Exception {
		int parkingSpotId = parkingService.findAndAllotParking(vehicle);
		int ticketId = ticketService.generateTicket(vehicle.licenceNumber, parkingSpotId);
		return ticketId;
	}

	public boolean closeTicket(int ticketId){
		Double price = ticketService.calculatePrice(ticketId);
		System.out.println("ticketId: " + ticketId + ", price: " + price);
		return ticketService.closeTicket(ticketId);
	}
}

public class Main {
	public static void main(String[] args) {
		TicketService ticketService = new TicketService(PricingType.HOURLY);
		ParkingService parkingService = new ParkingService(2);
		BookingService bookingService = new BookingService(parkingService, ticketService);

		Vehicle largeCar = new Vehicle("CAR_01", VehicleType.CAR, Size.LARGE);
		Vehicle mediumCar = new Vehicle("CAR_02", VehicleType.CAR, Size.MEDIUM);
		Vehicle bike = new Vehicle("BIKE_01", VehicleType.BIKE, Size.MEDIUM);

		parkingService.addParkingSpot(0, VehicleType.CAR, Size.SMALL);
		parkingService.addParkingSpot(0, VehicleType.CAR, Size.MEDIUM);
		parkingService.addParkingSpot(1, VehicleType.BIKE, Size.MEDIUM);


		try {
			int ticketId1 = bookingService.bookParking(bike);
			int ticketId2 = bookingService.bookParking(mediumCar);
			int ticketId3 = bookingService.bookParking(largeCar);

			bookingService.closeTicket(ticketId1);
			bookingService.closeTicket(ticketId2);
			bookingService.closeTicket(ticketId3);
		} catch (Exception e){
			System.out.println(e.getMessage());
		}

	}
}
