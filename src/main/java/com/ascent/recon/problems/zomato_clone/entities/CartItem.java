package com.ascent.recon.problems.zomato_clone.entities;

import lombok.Data;

@Data
public class CartItem {
	Long id;
	MenuItem item;
	int quantity;
}
