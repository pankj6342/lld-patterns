package com.ascent.recon.problems.zomato_clone.interfaces.impl;

import com.ascent.recon.problems.zomato_clone.interfaces.NotificationStrategy;

public class SMSNotification implements NotificationStrategy {

	@Override
	public void publishNotification(Long userId, String message) {
		System.out.printf("SMS notification published to user %s : %s%n", userId, message);
	}
}
