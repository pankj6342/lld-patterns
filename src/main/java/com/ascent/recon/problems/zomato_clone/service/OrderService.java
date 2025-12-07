package com.ascent.recon.problems.zomato_clone.service;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.ascent.recon.problems.zomato_clone.entities.Order;

public class OrderService {
	List<Order> orders = new ArrayList<>();

	public void placeOrder(Order order) {
		order.setId(UUID.randomUUID().node());
		orders.add(order);
	}

	public List<Order> getAllOrdersForUser(Long userId){
		return orders.stream().filter(o -> o.getUser().getId().equals(userId))
			.sorted((i, j)-> Math.toIntExact(i.getTimestamp().getTime() - j.getTimestamp().getTime()))
			.toList();
	}

	public List<Order> getAllOrdersForRestaurant(Long restaurantId){
		return orders.stream().filter(o -> o.getRestaurant().getId() == restaurantId)
			.sorted((i, j)-> Math.toIntExact(i.getTimestamp().getTime() - j.getTimestamp().getTime()))
			.toList();
	}
}
