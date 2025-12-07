package com.ascent.recon.problems.zomato_clone.service;

import lombok.AllArgsConstructor;

import com.ascent.recon.problems.zomato_clone.interfaces.NotificationStrategy;

public class NotificationService {
	void publishNotification(NotificationStrategy strategy, Long userId, String message){
		strategy.publishNotification(userId, message);
	}

}
