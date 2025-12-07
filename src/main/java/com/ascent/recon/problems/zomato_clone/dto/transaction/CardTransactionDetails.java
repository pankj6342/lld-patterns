package com.ascent.recon.problems.zomato_clone.dto.transaction;

import java.util.Date;

import lombok.Data;
import lombok.EqualsAndHashCode;

@EqualsAndHashCode(callSuper = true)
@Data
public class CardTransactionDetails extends TransactionDetails {
	String cardNumber;
	String payeeAccountNumber;
	String cvv;
	Date expiry;
}
