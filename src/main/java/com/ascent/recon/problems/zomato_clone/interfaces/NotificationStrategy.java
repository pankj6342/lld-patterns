package com.ascent.recon.problems.zomato_clone.interfaces;

public interface NotificationStrategy {
	void publishNotification(Long userId, String message);
}
