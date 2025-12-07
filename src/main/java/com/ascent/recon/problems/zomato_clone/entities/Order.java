package com.ascent.recon.problems.zomato_clone.entities;

import java.math.BigDecimal;
import java.util.Date;
import java.util.List;

import lombok.Data;

@Data
public class Order {
	Long id;
	User user;
	Restaurant restaurant;
	List<CartItem> cartItems;
	Date timestamp;

	public BigDecimal getTotalPrice() {
		BigDecimal total = BigDecimal.ZERO;
		for (CartItem cartItem : cartItems) {
			BigDecimal amount = cartItem.getItem().getPrice().multiply(BigDecimal.valueOf(cartItem.getQuantity()));
			total = total.add(amount);
		}
		return total;
	}
}
