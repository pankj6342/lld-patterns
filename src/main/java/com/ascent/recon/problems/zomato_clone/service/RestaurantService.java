package com.ascent.recon.problems.zomato_clone.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import com.ascent.recon.problems.zomato_clone.entities.MenuItem;
import com.ascent.recon.problems.zomato_clone.entities.Restaurant;
import com.ascent.recon.problems.zomato_clone.enums.FoodPreference;
import com.ascent.recon.problems.zomato_clone.enums.ItemCategory;
import com.ascent.recon.problems.zomato_clone.dto.searchfilter.SearchFilter;

public class RestaurantService {
	List<Restaurant> restaurantList = new ArrayList<>();

	public void addRestaurant(Restaurant restaurant){
		restaurantList.add(restaurant);
	}

	public List<Restaurant> getRestaurantsBy(SearchFilter searchFilter) {
		return restaurantList.stream()
			.filter(r -> r.getName().contains(searchFilter.getSearchText())
				&& r.getCity().equals(searchFilter.getCity())
			)
			.toList();
	}

	public List<MenuItem> getAllMenuItemsBy(Long restaurantId, ItemCategory category, FoodPreference preference) {
		Restaurant restaurant = restaurantList.stream()
			.filter(r -> r.getId() == restaurantId)
			.findFirst()
			.orElse(null);

		if (Objects.isNull(restaurant)) {
			System.out.println("Restaurant Not Found");
			return Collections.emptyList();
		}

		return restaurant.getMenuItems().keySet().stream().filter(
			i -> {
				boolean categoryCondition = category == null ? Boolean.TRUE : i.getCategory().equals(category);
				boolean foodTypeCondition = preference == null ? Boolean.TRUE : i.getFoodType().equals(preference);
				return categoryCondition && foodTypeCondition;
			}
		).toList();
	}
}
