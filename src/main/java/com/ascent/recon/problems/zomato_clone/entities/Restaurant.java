package com.ascent.recon.problems.zomato_clone.entities;
import java.util.Map;

import lombok.AllArgsConstructor;
import lombok.Data;

import com.ascent.recon.problems.zomato_clone.enums.City;

@Data
@AllArgsConstructor
public class Restaurant {
	long id;
	String name;
	City city;
	Map<MenuItem, Long> menuItems; //stored stock quantity.
}
