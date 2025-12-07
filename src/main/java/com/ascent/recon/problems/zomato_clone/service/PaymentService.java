package com.ascent.recon.problems.zomato_clone.service;

import com.ascent.recon.problems.zomato_clone.dto.payment.PaymentResult;
import com.ascent.recon.problems.zomato_clone.dto.transaction.TransactionDetails;
import com.ascent.recon.problems.zomato_clone.interfaces.PaymentStrategy;

public class PaymentService {
	public PaymentResult pay(TransactionDetails transactionDetails, PaymentStrategy strategy) {
		return strategy.pay(transactionDetails);
	}
}
