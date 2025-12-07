package com.ascent.recon.problems.zomato_clone.service;

import java.util.ArrayList;
import java.util.List;

import com.ascent.recon.problems.zomato_clone.entities.User;

public class UserService {
	List<User> users = new ArrayList<>();

	public void addUser(User user) {
		users.add(user);
	}
}
