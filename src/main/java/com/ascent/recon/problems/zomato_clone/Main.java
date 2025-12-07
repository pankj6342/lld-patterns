package com.ascent.recon.problems.zomato_clone;

import com.ascent.recon.problems.zomato_clone.interfaces.impl.SMSNotification;
import com.ascent.recon.problems.zomato_clone.service.CartService;
import com.ascent.recon.problems.zomato_clone.service.NotificationService;
import com.ascent.recon.problems.zomato_clone.service.OrderService;
import com.ascent.recon.problems.zomato_clone.service.PaymentService;
import com.ascent.recon.problems.zomato_clone.service.RestaurantService;
import com.ascent.recon.problems.zomato_clone.service.UserService;

public class Main {
	public static void main(String[] args) {
		RestaurantService restaurantService = new RestaurantService();
		NotificationService notificationService = new NotificationService();
		PaymentService paymentService = new PaymentService();
		CartService cartService = new CartService();
		OrderService orderService = new OrderService();
		UserService userService = new UserService();

		ZomatoMain driver = new ZomatoMain(restaurantService, notificationService, paymentService, cartService, orderService, userService);
		driver.simulate();
	}
}