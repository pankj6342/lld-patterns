package com.ascent.recon.problems.zomato_clone;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import lombok.AllArgsConstructor;
import lombok.RequiredArgsConstructor;

import com.ascent.recon.problems.zomato_clone.entities.MenuItem;
import com.ascent.recon.problems.zomato_clone.entities.Restaurant;
import com.ascent.recon.problems.zomato_clone.entities.User;
import com.ascent.recon.problems.zomato_clone.enums.City;
import com.ascent.recon.problems.zomato_clone.enums.FoodPreference;
import com.ascent.recon.problems.zomato_clone.enums.ItemCategory;
import com.ascent.recon.problems.zomato_clone.service.CartService;
import com.ascent.recon.problems.zomato_clone.service.NotificationService;
import com.ascent.recon.problems.zomato_clone.service.OrderService;
import com.ascent.recon.problems.zomato_clone.service.PaymentService;
import com.ascent.recon.problems.zomato_clone.service.RestaurantService;
import com.ascent.recon.problems.zomato_clone.service.UserService;
import com.ascent.recon.problems.zomato_clone.utils.SearchFilter;

@RequiredArgsConstructor
public class ZomatoMain {
	private final RestaurantService restaurantService;
	private final NotificationService notificationService;
	private final PaymentService paymentService;
	private final CartService cartService;
	private final OrderService orderService;
	private final UserService userService;

	public void simulate() {
		MenuItem pizza = new MenuItem(ItemCategory.FOOD, FoodPreference.VEG, "Pizza", BigDecimal.valueOf(100.0));
		MenuItem coke = new MenuItem(ItemCategory.DRINK, FoodPreference.VEG, "Diet Coke", BigDecimal.valueOf(50.0));
		MenuItem nonVegPizza = new MenuItem(ItemCategory.FOOD, FoodPreference.NON_VEG, "Non Veg Pizza", BigDecimal.valueOf(200.0));
		Map<MenuItem, Long> menu1 = new HashMap(Map.of(pizza, 10, coke, 20, nonVegPizza, 1));
		Map<MenuItem, Long> menu2 = new HashMap(Map.of(pizza, 20, coke, 10, nonVegPizza, 0));

		Restaurant restaurant1 = new Restaurant(1L, "Katappa Capitals", City.BENGALURU, menu1);
		Restaurant restaurant2 = new Restaurant(2L, "Kapil Parathe", City.MUMBAI, menu2);

		restaurantService.addRestaurant(restaurant1);
		restaurantService.addRestaurant(restaurant2);

		User user1 = new User(1L, "Shubham", "shubham@gmail.com", "helloworld", "9999999999");
		User user2 = new User(2L, "Lakshay", "lakshay@gmail.com", "helloworld", "9999999990");

		userService.addUser(user1);
		userService.addUser(user2);

		List<Restaurant> restaurants = restaurantService.getRestaurantsBy(SearchFilter.builder()
			.city(City.BENGALURU)
			.preference(FoodPreference.VEG)
			.searchText("Katappa")
			.build());
		System.out.println("Restaurants with search *katappa*: " + restaurants.stream().map(Restaurant::getName).toList());

		Restaurant restaurant = restaurants.get(0);
		List<MenuItem> menuItems = restaurantService.getAllMenuItemsBy(restaurant.getId(), ItemCategory.FOOD, FoodPreference.VEG);
		System.out.printf("Menu items for restaurant %s, FOOD, VEG, are: %s\n", restaurant.getName(), menuItems.stream().map(MenuItem::getName).toList());
	}
}
