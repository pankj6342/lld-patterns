package com.ascent.recon.problems.zomato_clone.dto.searchfilter;

import lombok.Builder;
import lombok.Data;

import com.ascent.recon.problems.zomato_clone.enums.City;
import com.ascent.recon.problems.zomato_clone.enums.FoodPreference;

@Data
@Builder
public class SearchFilter {
	City city;
	FoodPreference preference;
	String searchText;
}
