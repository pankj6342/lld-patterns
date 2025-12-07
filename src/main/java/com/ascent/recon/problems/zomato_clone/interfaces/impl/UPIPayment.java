package com.ascent.recon.problems.zomato_clone.interfaces.impl;

import com.ascent.recon.problems.zomato_clone.dto.payment.PaymentResult;
import com.ascent.recon.problems.zomato_clone.dto.transaction.TransactionDetails;
import com.ascent.recon.problems.zomato_clone.interfaces.PaymentStrategy;

public class UPIPayment implements PaymentStrategy {
	@Override
	public PaymentResult pay(TransactionDetails transactionDetails) {
		//Payment done using upi
		System.out.println("UPI Payment Completed");
		return new PaymentResult(PaymentResult.Status.SUCCESS, "UPI Payment Successful");
	}
}
