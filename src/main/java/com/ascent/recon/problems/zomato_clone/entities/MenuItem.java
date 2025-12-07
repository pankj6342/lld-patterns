package com.ascent.recon.problems.zomato_clone.entities;

import java.math.BigDecimal;

import lombok.AllArgsConstructor;
import lombok.Data;

import com.ascent.recon.problems.zomato_clone.enums.FoodPreference;
import com.ascent.recon.problems.zomato_clone.enums.ItemCategory;

@Data
@AllArgsConstructor
public class MenuItem {
	ItemCategory category;
	FoodPreference foodType;
	String name;
	BigDecimal price;
}
