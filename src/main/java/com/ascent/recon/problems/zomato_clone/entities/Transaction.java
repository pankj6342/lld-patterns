package com.ascent.recon.problems.zomato_clone.entities;

import lombok.Data;

import com.ascent.recon.problems.zomato_clone.dto.transaction.TransactionDetails;

@Data
public class Transaction {
	Long id;
	TransactionDetails details;
}
