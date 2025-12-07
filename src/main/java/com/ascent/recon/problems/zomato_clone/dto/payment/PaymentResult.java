package com.ascent.recon.problems.zomato_clone.dto.payment;

import lombok.AllArgsConstructor;
import lombok.Data;

@Data
@AllArgsConstructor
public class PaymentResult {
	public enum Status {
		SUCCESS,
		FAILURE
	}
	Status status;
	String message;
}
