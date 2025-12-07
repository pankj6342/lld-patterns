package com.ascent.recon.problems.zomato_clone.interfaces;

import com.ascent.recon.problems.zomato_clone.dto.payment.PaymentResult;
import com.ascent.recon.problems.zomato_clone.dto.transaction.TransactionDetails;

public interface PaymentStrategy {
	PaymentResult pay(TransactionDetails transaction);
}
