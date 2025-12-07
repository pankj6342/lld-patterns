package com.ascent.recon.problems.zomato_clone.service;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import com.ascent.recon.problems.zomato_clone.entities.CartItem;

public class CartService {
	Map<Long, List<CartItem>> userCartMap;

	List<CartItem> getCartByUserId(){
		return Collections.emptyList();
	}

	void addItemToCart(Long userId, CartItem cartItem){

	}

	void removeItemFromCart(Long userId, Long cardItemId){

	}
}
