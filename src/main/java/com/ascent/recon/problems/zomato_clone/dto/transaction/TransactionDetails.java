package com.ascent.recon.problems.zomato_clone.dto.transaction;

import java.math.BigDecimal;
import java.util.Date;

import lombok.Data;

@Data
public abstract class TransactionDetails {
	Date timestamp;
	String referenceNumber;
	BigDecimal amount;
}
